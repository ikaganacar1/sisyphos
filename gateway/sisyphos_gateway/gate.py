import asyncio
from contextlib import asynccontextmanager


class ModelGate:
    """At most `per_model` concurrent runs, all on one model at a time."""

    def __init__(self, per_model: int = 2):
        self._per_model = per_model
        self._model: str | None = None
        self._count = 0
        self._condition = asyncio.Condition()

    def _free_for(self, model: str) -> bool:
        return self._count == 0 or (self._model == model and self._count < self._per_model)

    @property
    def busy_model(self) -> str | None:
        """The model runs are using right now, or None when the gate is idle."""
        return self._model if self._count else None

    @asynccontextmanager
    async def slot(self, model: str):
        async with self._condition:
            await self._condition.wait_for(lambda: self._free_for(model))
            self._model = model
            self._count += 1
        try:
            yield
        finally:
            async with self._condition:
                self._count -= 1
                if self._count == 0:
                    self._model = None
                self._condition.notify_all()
