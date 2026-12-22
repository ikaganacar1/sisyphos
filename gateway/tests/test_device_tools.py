import pytest

from sisyphos_gateway.device_tools import DeviceTools, OfferedTool, parse_tools
from sisyphos_gateway.events import EventBus, wire

STATUS = {"name": "device.status", "version": 1, "decision": "auto"}


def test_parse_tools_accepts_a_valid_list():
    assert parse_tools([STATUS, {"name": "device.time", "version": 2, "decision": "ask"}]) == (
        OfferedTool("device.status", 1, "auto"), OfferedTool("device.time", 2, "ask"))


@pytest.mark.parametrize("raw", [
    None, "x", {"name": "device.status"}, [STATUS] * 33, [1], [{**STATUS, "name": "Device.Status"}],
    [{**STATUS, "name": "a" * 65}], [{**STATUS, "version": 0}], [{**STATUS, "version": True}],
    [{**STATUS, "version": "1"}], [{**STATUS, "decision": "deny"}], [STATUS, STATUS],
], ids=["none", "string", "object", "too-many", "not-object", "upper", "long", "v0", "bool", "str-version",
        "deny", "duplicate"])
def test_parse_tools_treats_anything_malformed_as_no_tools(raw):
    assert parse_tools(raw) == ()


def test_offer_follows_the_newest_hello_and_the_last_socket():
    tools = DeviceTools()
    tools.attach("d1", parse_tools([STATUS]))
    tools.attach("d1", ())  # a second socket of the same device, newer hello: offers nothing
    assert tools.is_connected("d1") and tools.offered("d1") == {}
    tools.detach("d1")
    assert tools.is_connected("d1")
    tools.detach("d1")
    assert not tools.is_connected("d1") and tools.offered("d1") == {}


@pytest.mark.anyio
async def test_a_subscription_without_device_sees_only_broadcast_events(store):
    bus = EventBus(store)
    anonymous, mine = bus.subscribe(), bus.subscribe("A")
    bus.publish("all", {})
    bus.publish("mine", {}, device_id="A")
    assert anonymous.queue.qsize() == 1 and mine.queue.qsize() == 2
    assert [e["type"] for e in bus.replay(0)] == ["all"]
    assert [e["type"] for e in bus.replay(0, "A")] == ["all", "mine"]


def test_wire_drops_the_routing_field():
    event = {"seq": 1, "ts": "t", "type": "tool.proposal", "data": {}, "device_id": "A"}
    assert wire(event) == {"seq": 1, "ts": "t", "type": "tool.proposal", "data": {}}
