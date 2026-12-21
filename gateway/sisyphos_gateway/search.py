"""Search provider interface. P2 adds the SearXNG implementation."""

from collections.abc import Callable
from typing import Protocol

from .prompt import Source

StageCallback = Callable[..., None]


class SearchProvider(Protocol):
    async def gather(self, text: str, history: list[dict], model: str, on_stage: StageCallback) -> list[Source]:
        ...


class NullSearch:
    async def gather(self, text, history, model, on_stage):
        on_stage("searching", "Web araması henüz kurulmadı.")
        return []
