"""Ordered event log with live fan-out to WebSocket subscribers (spec §5.2).

Call publish() and deliver() only on the event-loop thread: asyncio queues are not thread-safe.
"""

import asyncio

from .store import utcnow


class Subscription:
    def __init__(self, size: int, device_id: str | None = None):
        self.queue: asyncio.Queue = asyncio.Queue(size)
        self.overflowed = False
        self.device_id = device_id


def visible_to(event: dict, device_id: str | None) -> bool:
    """A scoped event is for its own device only (spec §11.5); everything else is for everyone."""
    owner = event.get("device_id")
    return owner is None or owner == device_id


def wire(event: dict) -> dict:
    """The frame a client gets: the routing field never leaves the gateway."""
    return {"seq": event["seq"], "ts": event["ts"], "type": event["type"], "data": event["data"]}


class EventBus:
    def __init__(self, store, max_rows: int = 50_000, max_days: int = 7, queue_size: int = 2000):
        self._store = store
        self._max_rows = max_rows
        self._max_days = max_days
        self._queue_size = queue_size
        self._subscriptions: set[Subscription] = set()

    def publish(self, type_: str, data: dict, device_id: str | None = None) -> dict:
        if device_id is None:  # the common case keeps the plain two-argument store call
            return self.deliver(self._store.append_event(type_, data))
        return self.deliver(self._store.append_event(type_, data, device_id=device_id))

    def deliver(self, event: dict) -> dict:
        """Fan out an event that is already in the log."""
        for subscription in list(self._subscriptions):
            if not visible_to(event, subscription.device_id):
                continue
            try:
                subscription.queue.put_nowait(event)
            except asyncio.QueueFull:
                subscription.overflowed = True
                self._subscriptions.discard(subscription)
        return event

    def subscribe(self, device_id: str | None = None) -> Subscription:
        subscription = Subscription(self._queue_size, device_id)
        self._subscriptions.add(subscription)
        return subscription

    def unsubscribe(self, subscription: Subscription) -> None:
        self._subscriptions.discard(subscription)

    @property
    def subscriber_count(self) -> int:
        return len(self._subscriptions)

    def replay(self, last_seq: int, device_id: str | None = None) -> list[dict] | None:
        """Events after `last_seq`, or None when the client must reload over REST."""
        low, high = self._store.event_bounds()
        if last_seq > high:
            return None
        if last_seq == high:
            return []
        if last_seq + 1 < low or high - last_seq > self._max_rows:
            return None
        return self._store.events_after(last_seq, limit=self._max_rows, device_id=device_id)

    def reset_event(self) -> dict:
        _, high = self._store.event_bounds()
        return {"seq": high, "ts": utcnow(), "type": "sync.reset", "data": {"latest_seq": high}}

    def prune(self) -> None:
        self._store.prune_events(self._max_rows, self._max_days)
