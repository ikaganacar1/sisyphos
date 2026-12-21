"""Search providers: the interface, the placeholder and the SearXNG-backed WebSearch (spec §7)."""

import asyncio
import contextlib
import logging
import time
from collections.abc import Callable
from typing import Protocol

from .prompt import Source
from .reader import Page, ReadError

StageCallback = Callable[..., None]


class SearchProvider(Protocol):
    async def gather(self, text: str, history: list[dict], model: str, on_stage: StageCallback) -> list[Source]:
        ...


class NullSearch:
    async def gather(self, text, history, model, on_stage):
        on_stage("searching", "Web araması henüz kurulmadı.")
        return []


REWRITE_SYSTEM = ("Son kullanıcı mesajı için bağlamdan bağımsız, tek satırlık bir web arama sorgusu yaz. "
                  "Yalnız sorguyu yaz.")
REWRITE_TIMEOUT_SECONDS = 10.0
REWRITE_TURNS = 4
REWRITE_TURN_CHARS = 500
QUERY_MAX_CHARS = 300
QUERY_MIN_CHARS = 2
LOG = logging.getLogger(__name__)


class WebSearch:
    """Rewrite the query, ask SearXNG, read the top pages and return them as sources (spec §7, plan E6-E14).

    gather() runs inside the run's gate slot, so the rewrite never acquires the gate again.
    """

    def __init__(self, searxng, reader, upstream, capabilities, pages: int = 4):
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
        sources, seen = [], set()
        for hit, page in zip(chosen, pages):
            if page is not None:
                source = Source(len(sources) + 1, page.title or hit.title, page.url, page.text,
                                page.published or hit.published)
            elif hit.snippet:
                source = Source(len(sources) + 1, hit.title, hit.url, hit.snippet, hit.published,
                                read_status="snippet")
            else:
                continue
            if source.url in seen:
                continue
            seen.add(source.url)
            sources.append(source)
        unread = sum(1 for source in sources if source.read_status == "snippet")
        if unread:
            on_stage("reading", f"{unread}/{len(chosen)} sayfa okunamadı; arama özeti kullanıldı.")
        LOG.info("web search: query_length=%d hits=%d read=%d snippets=%d seconds=%.1f", len(query), len(hits),
                 len(sources) - unread, unread, time.monotonic() - started)
        return sources

    async def _read(self, hit) -> Page | None:
        try:
            return await self._reader.read(hit.url)
        except ReadError as exc:
            LOG.info("page not read: %s", exc)
        except Exception as exc:
            LOG.warning("page read failed unexpectedly: %s", type(exc).__name__)
        return None

    async def _query(self, text: str, history: list[dict], model: str) -> str:
        fallback = text[:QUERY_MAX_CHARS]
        if not history:
            return fallback
        turns = [("Kullanıcı" if m["role"] == "user" else "Asistan", m["text"][:REWRITE_TURN_CHARS])
                 for m in history[-REWRITE_TURNS:]]
        lines = [f"{who}: {body}" for who, body in turns] + [f"Yeni kullanıcı mesajı: {text[:REWRITE_TURN_CHARS * 2]}"]
        payload = {"model": model, "max_tokens": 256, "temperature": 0, **self._capabilities.quick_options(model),
                   "messages": [{"role": "system", "content": REWRITE_SYSTEM},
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
