"""SearXNG client: one query per second, a short cache and hit selection (spec §7.2, plan E8, E9, E12)."""

import asyncio
import json
import logging
import time
import unicodedata
from collections import OrderedDict
from dataclasses import dataclass
from urllib.parse import urldefrag, urlsplit

import httpx

LOG = logging.getLogger(__name__)
REQUEST_TIMEOUT_SECONDS = 10.0
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
TITLE_MAX_CHARS = 300
URL_MAX_CHARS = 2048
SNIPPET_MAX_CHARS = 1000


class SearchError(Exception):
    """SearXNG could not answer; the message never contains the query (E12)."""


@dataclass(frozen=True)
class Hit:
    url: str
    title: str
    snippet: str
    published: str | None


def _host(url: str) -> str | None:
    try:
        host = urlsplit(url).hostname
    except ValueError:
        return None
    if not host:
        return None
    host = host.lower()
    return host[4:] if host.startswith("www.") else host


def _clean(value, limit: int) -> str:
    """Text for display: control and format characters removed, whitespace (newlines too) folded, capped."""
    if not isinstance(value, str):
        return ""
    kept = "".join(c for c in value if c in "\t\n" or unicodedata.category(c) not in ("Cc", "Cf"))
    return " ".join(kept.split())[:limit]


def _hit_of(item, seen: set[str], per_host: dict[str, int], per_domain: int) -> Hit | None:
    """A Hit for one result, or None if it is unusable (never raises on a bad item)."""
    if not isinstance(item, dict) or not isinstance(item.get("url"), str):
        return None
    url = urldefrag(item["url"].strip())[0]
    if not url or len(url) > URL_MAX_CHARS:
        return None
    parsed = httpx.URL(url)
    if parsed.scheme not in ("http", "https") or not parsed.host:
        return None
    host = _host(url)
    if host is None or url in seen or per_host.get(host, 0) >= per_domain:
        return None
    seen.add(url)
    per_host[host] = per_host.get(host, 0) + 1
    published = item.get("publishedDate")
    return Hit(url=url, title=_clean(item.get("title"), TITLE_MAX_CHARS),
               snippet=_clean(item.get("content"), SNIPPET_MAX_CHARS),
               published=published[:10] if isinstance(published, str) and published else None)


def select_hits(results: list[dict], limit: int = 8, per_domain: int = 2) -> list[Hit]:
    """SearXNG's order, http(s) with a host, unique URLs (fragment removed), at most `per_domain` per host.

    Every item is judged on its own: a malformed one is skipped, never an error. Titles and snippets lose control
    characters and are capped.
    """
    hits: list[Hit] = []
    seen: set[str] = set()
    per_host: dict[str, int] = {}
    for item in results:
        if len(hits) >= limit:
            break
        try:
            hit = _hit_of(item, seen, per_host, per_domain)
        except Exception:
            continue
        if hit is not None:
            hits.append(hit)
    return hits


class SearxngClient:
    def __init__(self, base_url: str, *, transport=None, clock=time.monotonic, sleep=asyncio.sleep,
                 min_interval: float = 1.0, cache_seconds: float = 1200.0, cache_size: int = 256):
        self._http = httpx.AsyncClient(base_url=base_url, timeout=REQUEST_TIMEOUT_SECONDS, trust_env=False,
                                       transport=transport)
        self._clock = clock
        self._sleep = sleep
        self._min_interval = min_interval
        self._cache_seconds = cache_seconds
        self._cache_size = cache_size
        self._cache: OrderedDict[tuple[str, str], tuple[float, list[Hit]]] = OrderedDict()
        self._lock = asyncio.Lock()
        self._last_request: float | None = None

    def _cached(self, key: tuple[str, str]) -> list[Hit] | None:
        entry = self._cache.get(key)
        if entry is None:
            return None
        if self._clock() - entry[0] >= self._cache_seconds:
            del self._cache[key]
            return None
        return list(entry[1])

    async def search(self, query: str, language: str = "auto") -> list[Hit]:
        key = (" ".join(query.lower().split()), language)
        cached = self._cached(key)
        if cached is not None:
            LOG.info("searxng cache hit: query_length=%d hits=%d", len(query), len(cached))
            return cached
        async with self._lock:
            cached = self._cached(key)  # an identical query may have finished while this one waited
            if cached is not None:
                return cached
            if self._last_request is not None:
                wait = self._min_interval - (self._clock() - self._last_request)
                if wait > 0:
                    await self._sleep(wait)
            self._last_request = self._clock()
            hits = await self._request(query, language)
            if hits:  # an empty answer may be a transient engine failure: never cached
                self._cache[key] = (self._clock(), hits)
                while len(self._cache) > self._cache_size:
                    self._cache.popitem(last=False)
        return list(hits)

    @staticmethod
    async def _bounded_body(response: httpx.Response) -> bytes:
        declared = response.headers.get("content-length", "")
        if declared.isdigit() and int(declared) > MAX_RESPONSE_BYTES:
            LOG.warning("searxng answer refused: too large")
            raise SearchError("SearXNG yanıtı çok büyük.")
        body = bytearray()
        async for chunk in response.aiter_bytes():
            body += chunk
            if len(body) > MAX_RESPONSE_BYTES:
                LOG.warning("searxng answer refused: too large")
                raise SearchError("SearXNG yanıtı çok büyük.")
        return bytes(body)

    async def _request(self, query: str, language: str) -> list[Hit]:
        started = time.monotonic()
        try:
            async with self._http.stream("GET", "/search", params={"q": query, "format": "json", "language": language,
                                                                  "safesearch": 0}) as response:
                if response.status_code != 200:
                    LOG.warning("searxng answered %s", response.status_code)
                    raise SearchError("SearXNG beklenmeyen bir durum döndürdü.")
                body = await self._bounded_body(response)
        except httpx.HTTPError as error:  # httpx messages can carry the URL, hence the query: type only
            LOG.warning("searxng request failed: %s", type(error).__name__)
            raise SearchError("SearXNG'e ulaşılamadı.") from None
        try:
            results = json.loads(body).get("results")
        except (ValueError, AttributeError, RecursionError):  # RecursionError: deeply nested JSON
            results = None
        if not isinstance(results, list):
            raise SearchError("SearXNG geçersiz bir yanıt döndürdü.")
        hits = select_hits(results)
        LOG.info("searxng: query_length=%d hits=%d seconds=%.2f", len(query), len(hits), time.monotonic() - started)
        LOG.debug("searxng query: %r", query)
        return hits

    async def aclose(self) -> None:
        await self._http.aclose()
