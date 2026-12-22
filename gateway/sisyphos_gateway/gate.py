import asyncio
from collections import deque
from contextlib import asynccontextmanager


class ModelGate:
    """At most `per_model` concurrent runs, all on one model at a time, admitted in FIFO order."""

    def __init__(self, per_model: int = 2):
        self._per_model = per_model
        self._model: str | None = None
        self._count = 0
        self._waiters: deque[tuple[str, asyncio.Future]] = deque()

    def _can_enter(self, model: str) -> bool:
        return self._count == 0 or (self._model == model and self._count < self._per_model)

    def _admit(self, model: str) -> None:
        self._model = model
        self._count += 1

    def _wake(self) -> None:
        while self._waiters:
            model, future = self._waiters[0]
            if future.done():  # cancelled while queued
                self._waiters.popleft()
                continue
            if not self._can_enter(model):
                return
            self._waiters.popleft()
            self._admit(model)
            future.set_result(None)

    def _leave(self) -> None:
        self._count -= 1
        if self._count == 0:
            self._model = None
        self._wake()

    def free_for(self, model: str) -> bool:
        """Whether `slot(model)` would be granted at once, without waiting."""
        return not self._waiters and self._can_enter(model)

    @property
    def busy_model(self) -> str | None:
        """The model runs are using right now, or None when the gate is idle."""
        return self._model if self._count else None

    @asynccontextmanager
    async def slot(self, model: str):
        if self.free_for(model):
            self._admit(model)
        else:
            future = asyncio.get_running_loop().create_future()
            self._waiters.append((model, future))
            try:
                await future
            except asyncio.CancelledError:
                if future.done() and not future.cancelled():
                    self._leave()  # admitted just as it was cancelled
                else:
                    self._wake()  # a cancelled head must not block those behind it
                raise
        try:
            yield
        finally:
            self._leave()
