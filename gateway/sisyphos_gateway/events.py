"""Ordered event log with live fan-out to WebSocket subscribers (spec §5.2).

Call publish() and deliver() only on the event-loop thread: asyncio queues are not thread-safe.
"""

import asyncio

from .store import utcnow


class Subscription:
    def __init__(self, size: int):
        self.queue: asyncio.Queue = asyncio.Queue(size)
        self.overflowed = False


class EventBus:
    def __init__(self, store, max_rows: int = 50_000, max_days: int = 7, queue_size: int = 2000):
        self._store = store
        self._max_rows = max_rows
        self._max_days = max_days
        self._queue_size = queue_size
        self._subscriptions: set[Subscription] = set()

    def publish(self, type_: str, data: dict) -> dict:
        return self.deliver(self._store.append_event(type_, data))

    def deliver(self, event: dict) -> dict:
        """Fan out an event that is already in the log."""
        for subscription in list(self._subscriptions):
            try:
                subscription.queue.put_nowait(event)
            except asyncio.QueueFull:
                subscription.overflowed = True
                self._subscriptions.discard(subscription)
        return event

    def subscribe(self) -> Subscription:
        subscription = Subscription(self._queue_size)
        self._subscriptions.add(subscription)
        return subscription

    def unsubscribe(self, subscription: Subscription) -> None:
        self._subscriptions.discard(subscription)

    @property
    def subscriber_count(self) -> int:
        return len(self._subscriptions)

    def replay(self, last_seq: int) -> list[dict] | None:
        """Events after `last_seq`, or None when the client must reload over REST."""
        low, high = self._store.event_bounds()
        if last_seq > high:
            return None
        if last_seq == high:
            return []
        if last_seq + 1 < low or high - last_seq > self._max_rows:
            return None
        return self._store.events_after(last_seq, limit=self._max_rows)

    def reset_event(self) -> dict:
        _, high = self._store.event_bounds()
        return {"seq": high, "ts": utcnow(), "type": "sync.reset", "data": {"latest_seq": high}}

    def prune(self) -> None:
        self._store.prune_events(self._max_rows, self._max_days)
