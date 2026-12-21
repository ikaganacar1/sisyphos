import pytest

from sisyphos_gateway.events import EventBus
from sisyphos_gateway.store import Store


@pytest.mark.anyio
async def test_publish_reaches_subscriber_and_log(tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    subscription = bus.subscribe()
    event = bus.publish("x", {"a": 1})
    assert await subscription.queue.get() == event
    assert bus.replay(0) == [event]
    assert bus.subscriber_count == 1
    bus.unsubscribe(subscription)
    assert bus.subscriber_count == 0


@pytest.mark.anyio
async def test_deliver_fans_out_an_already_stored_event(tmp_path):
    store = Store(tmp_path / "db.sqlite")
    bus = EventBus(store)
    subscription = bus.subscribe()
    event = store.append_event("x", {})
    assert bus.deliver(event) is event
    assert await subscription.queue.get() == event


def test_replay_rules(tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"), max_rows=2)
    assert bus.replay(0) == []
    events = [bus.publish("x", {"i": i}) for i in range(5)]
    assert bus.replay(events[2]["seq"]) == events[3:]
    assert bus.replay(events[4]["seq"]) == []
    assert bus.replay(events[4]["seq"] + 10) is None
    assert bus.replay(0) is None  # 5 behind with max_rows=2: a capped replay would skip events
    bus.prune()
    assert bus.replay(events[2]["seq"]) == events[3:]


def test_reset_event_points_at_latest(tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    last = [bus.publish("x", {}) for _ in range(3)][-1]
    reset = bus.reset_event()
    assert (reset["type"], reset["seq"], reset["data"]["latest_seq"]) == ("sync.reset", last["seq"], last["seq"])


@pytest.mark.anyio
async def test_slow_subscriber_overflows_and_is_dropped(tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"), queue_size=2)
    subscription = bus.subscribe()
    for _ in range(3):
        bus.publish("x", {})
    assert subscription.overflowed is True
    bus.publish("x", {})
    assert subscription.queue.qsize() == 2


def test_replay_after_the_log_is_emptied(tmp_path):
    store = Store(tmp_path / "db.sqlite")
    bus = EventBus(store)
    high = [bus.publish("x", {}) for _ in range(3)][-1]["seq"]
    store.prune_events(max_rows=0, max_days=7)
    assert bus.replay(high) == []
    assert bus.replay(high - 1) is None
    assert bus.publish("x", {})["seq"] == high + 1


def test_negative_last_seq_needs_a_reload(tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    bus.publish("x", {})
    assert bus.replay(-5) is None
