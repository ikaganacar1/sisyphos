class RunManager:
    def __init__(self, **dependencies):
        self._tasks = {}

    @property
    def active_count(self) -> int:
        return len(self._tasks)

    def recover(self) -> None:
        pass

    async def shutdown(self) -> None:
        pass
