"""SearXNG client: one query per second, a short cache and hit selection (spec §7.2, plan E8, E9, E12)."""

import asyncio
import logging
import time
from collections import OrderedDict
from dataclasses import dataclass
from urllib.parse import urldefrag, urlsplit

import httpx

LOG = logging.getLogger(__name__)
REQUEST_TIMEOUT_SECONDS = 10.0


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


def select_hits(results: list[dict], limit: int = 8, per_domain: int = 2) -> list[Hit]:
    """SearXNG's order, http(s) only, unique URLs (fragment removed), at most `per_domain` per host (www. ignored)."""
    hits: list[Hit] = []
    seen: set[str] = set()
    per_host: dict[str, int] = {}
    for item in results:
        if len(hits) >= limit:
            break
        if not isinstance(item, dict) or not isinstance(item.get("url"), str):
            continue
        url = urldefrag(item["url"].strip())[0]
        if urlsplit(url).scheme not in ("http", "https"):
            continue
        host = _host(url)
        if host is None or url in seen or per_host.get(host, 0) >= per_domain:
            continue
        seen.add(url)
        per_host[host] = per_host.get(host, 0) + 1
        published = item.get("publishedDate")
        title, snippet = item.get("title"), item.get("content")
        hits.append(Hit(url=url, title=title if isinstance(title, str) else "",
                        snippet=snippet if isinstance(snippet, str) else "",
                        published=published[:10] if isinstance(published, str) and published else None))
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
            self._cache[key] = (self._clock(), hits)
            while len(self._cache) > self._cache_size:
                self._cache.popitem(last=False)
        return list(hits)

    async def _request(self, query: str, language: str) -> list[Hit]:
        started = time.monotonic()
        try:
            response = await self._http.get("/search", params={"q": query, "format": "json", "language": language,
                                                               "safesearch": 0})
        except httpx.HTTPError as error:  # httpx messages can carry the URL, hence the query: type only
            LOG.warning("searxng request failed: %s", type(error).__name__)
            raise SearchError("SearXNG'e ulaşılamadı.") from None
        if response.status_code != 200:
            LOG.warning("searxng answered %s", response.status_code)
            raise SearchError("SearXNG beklenmeyen bir durum döndürdü.")
        try:
            results = response.json().get("results")
        except (ValueError, AttributeError):
            results = None
        if not isinstance(results, list):
            raise SearchError("SearXNG geçersiz bir yanıt döndürdü.")
        hits = select_hits(results)
        LOG.info("searxng: query_length=%d hits=%d seconds=%.2f", len(query), len(hits), time.monotonic() - started)
        LOG.debug("searxng query: %r", query)
        return hits

    async def aclose(self) -> None:
        await self._http.aclose()
