"""Search providers: the interface, the placeholder and the SearXNG-backed WebSearch (spec §7)."""

import asyncio
import contextlib
import logging
import time
from collections.abc import Callable
from datetime import date
from typing import Protocol

from .prompt import Source
from .reader import Page, PolicyError, ReadError
from .searxng import _host

StageCallback = Callable[..., None]


class SearchProvider(Protocol):
    async def gather(self, text: str, history: list[dict], model: str, on_stage: StageCallback) -> list[Source]:
        ...


class NullSearch:
    async def gather(self, text, history, model, on_stage):
        on_stage("searching", "Web araması henüz kurulmadı.")
        return []


REWRITE_SYSTEM = ("Bugünün tarihi: {today}. Son kullanıcı mesajı için bağlamdan bağımsız, tek satırlık bir web arama "
                  "sorgusu yaz: soru cümlesi değil, arama motoruna yazılacak anahtar kelimeler. Göreli zaman "
                  "ifadelerini (bugün, bu hafta, geçen ay) somut tarihe çevir. Yalnız sorguyu yaz.")
TR_MONTHS = ("Ocak", "Şubat", "Mart", "Nisan", "Mayıs", "Haziran", "Temmuz", "Ağustos", "Eylül", "Ekim", "Kasım",
             "Aralık")
REWRITE_TIMEOUT_SECONDS = 10.0
REWRITE_TURNS = 4
REWRITE_TURN_CHARS = 500
QUERY_MAX_CHARS = 300
QUERY_MIN_CHARS = 2
DOMAIN_CAP = 2
_DROPPED = object()  # a hit whose read was refused by policy: no source, no snippet
LOG = logging.getLogger(__name__)


class WebSearch:
    """Rewrite the query, ask SearXNG, read the top pages and return them as sources (spec §7, plan E6-E14).

    gather() runs inside the run's gate slot, so the rewrite never acquires the gate again.
    """

    def __init__(self, searxng, reader, upstream, capabilities, pages: int = 4, model_ready=None,
                 today: Callable[[], date] = date.today):
        # model_ready: async callable(model) -> bool; a cold model skips the rewrite (it must not load the model).
        self._model_ready = model_ready
        self._today = today
        self._searxng = searxng
        self._reader = reader
        self._upstream = upstream
        self._capabilities = capabilities
        self._pages = pages

    async def gather(self, text, history, model, on_stage) -> list[Source]:
        started = time.monotonic()
        on_stage("searching", "Web'de aranıyor.")
        query = await self._query(text, history, model)
        hits = await self._searxng.search(query)  # SearchError is handled by the caller
        if not hits:
            on_stage("searching", "Web aramasında sonuç bulunamadı.")
            LOG.info("web search: query_length=%d hits=0", len(query))
            return []
        chosen = hits[: self._pages]
        on_stage("reading", f"{len(chosen)} sayfa okunuyor.")
        pages = await asyncio.gather(*(self._read(hit) for hit in chosen))
        sources, seen, per_host = [], set(), {}
        for hit, page in zip(chosen, pages):
            if page is _DROPPED:
                continue
            if page is not None:
                source = Source(len(sources) + 1, page.title or hit.title, page.url, page.text,
                                page.published or hit.published)
            elif hit.snippet:
                source = Source(len(sources) + 1, hit.title, hit.url, hit.snippet, hit.published,
                                read_status="snippet")
            else:
                continue
            host = _host(source.url)  # the final URL's host: a redirect may land on a host already used
            if source.url in seen or per_host.get(host, 0) >= DOMAIN_CAP:
                continue
            seen.add(source.url)
            per_host[host] = per_host.get(host, 0) + 1
            sources.append(source)
        unread = sum(1 for source in sources if source.read_status == "snippet")
        if unread:
            on_stage("reading", f"{unread}/{len(chosen)} sayfa okunamadı; arama özeti kullanıldı.")
        LOG.info("web search: query_length=%d hits=%d read=%d snippets=%d seconds=%.1f", len(query), len(hits),
                 len(sources) - unread, unread, time.monotonic() - started)
        return sources

    async def _read(self, hit) -> Page | object | None:
        try:
            return await self._reader.read(hit.url)
        except PolicyError as exc:
            LOG.info("page dropped by policy: %s", type(exc).__name__)
            return _DROPPED
        except ReadError as exc:
            LOG.info("page not read: %s", type(exc).__name__)
        except Exception as exc:
            LOG.warning("page read failed unexpectedly: %s", type(exc).__name__)
        return None

    async def _query(self, text: str, history: list[dict], model: str) -> str:
        """A keyword query written by the chat model when it is already loaded; the user's own text otherwise.

        The first message is rewritten too: search engines (Bing above all) match a long natural-language question
        on its filler words ("bu", "hafta") and return unrelated pages (measured live, plan E5 amendment).
        """
        previous = next((m["text"] for m in reversed(history) if m["role"] == "user"), "")
        # The new question first: a long previous message must never push it out of the query.
        fallback = f"{text} {previous}"[:QUERY_MAX_CHARS] if previous else text[:QUERY_MAX_CHARS]
        if self._model_ready is not None and not await self._ready(model):
            LOG.info("query rewrite skipped: model not ready")
            return fallback
        turns = [("Kullanıcı" if m["role"] == "user" else "Asistan", m["text"][:REWRITE_TURN_CHARS])
                 for m in history[-REWRITE_TURNS:]]
        lines = [f"{who}: {body}" for who, body in turns] + [f"Yeni kullanıcı mesajı: {text[:REWRITE_TURN_CHARS * 2]}"]
        payload = {"max_tokens": 256, "temperature": 0, **self._capabilities.quick_options(model), "model": model,
                   "messages": [{"role": "system", "content": REWRITE_SYSTEM.format(today=self._today_text())},
                                {"role": "user", "content": "\n".join(lines)}]}
        try:
            query = await self._rewrite(payload)
        except Exception as exc:  # any failure, including a timeout, falls back to the user's own text
            LOG.info("query rewrite failed: %s", type(exc).__name__)
            return fallback
        if query is None or not QUERY_MIN_CHARS <= len(query) <= QUERY_MAX_CHARS:
            LOG.info("query rewrite unusable, using the message text")
            return fallback
        return query

    def _today_text(self) -> str:
        today = self._today()
        return f"{today.day} {TR_MONTHS[today.month - 1]} {today.year}"

    async def _ready(self, model: str) -> bool:
        try:
            return await self._model_ready(model)
        except Exception as exc:  # unknown state counts as ready, as the run's own loading check does
            LOG.info("model readiness unknown: %s", type(exc).__name__)
            return True

    async def _rewrite(self, payload: dict) -> str | None:
        """The first complete non-empty line of the answer; None when empty or longer than a query may be.

        Stops reading at that line (closing the stream aborts the generation upstream).
        """
        buffer = ""
        async with asyncio.timeout(REWRITE_TIMEOUT_SECONDS), \
                contextlib.aclosing(self._upstream.chat_stream(payload, {})) as stream:
            async for piece in stream:
                buffer += piece
                stripped = buffer.lstrip()
                if "\n" in stripped or len(stripped) > QUERY_MAX_CHARS + 2:
                    break
        lines = [line.strip().strip("\"'`“”‘’ ") for line in buffer.splitlines()]
        line = next((line for line in lines if line), "")
        return line or None
