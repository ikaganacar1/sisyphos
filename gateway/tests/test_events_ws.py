import types

import pytest
from starlette.websockets import WebSocketDisconnect

from sisyphos_gateway.routes import events as events_module
from tests.helpers import new_conversation, wait_run

URL = "/api/v1/events"


def hello(last_seq=0):
    return {"type": "hello", "data": {"last_seq": last_seq, "app_version": "test"}}


def test_socket_without_certificate_is_closed_4401(client):
    with client.websocket_connect(URL) as ws:
        with pytest.raises(WebSocketDisconnect) as closed:
            ws.receive_json()
    assert closed.value.code == 4401


def test_first_message_must_be_hello(client, device):
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json({"type": "ping"})
        with pytest.raises(WebSocketDisconnect) as closed:
            ws.receive_json()
    assert closed.value.code == 4400


def test_replays_a_finished_run(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = client.post(f"/api/v1/conversations/{conversation['id']}/messages",
                         json={"client_msg_id": "msg-0001", "text": "Selam"}, headers=headers).json()["run_id"]
    wait_run(client, headers, run_id)
    with client.websocket_connect(URL, headers=headers) as ws:
        ws.send_json(hello())
        events = []
        while not events or events[-1]["type"] != "run.done":
            events.append(ws.receive_json())
    seqs = [e["seq"] for e in events]
    assert seqs == sorted(seqs)
    assert "".join(e["data"]["text"] for e in events if e["type"] == "run.delta") == "Merhaba!"


def test_live_events_after_replay(client, device, ctx):
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(ctx.store.event_bounds()[1]))
        published = client.portal.call(ctx.bus.publish, "test.ping", {"n": 1})
        assert ws.receive_json() == published


def test_gap_sends_sync_reset(client, device, ctx):
    for i in range(5):
        ctx.store.append_event("x", {"i": i})
    ctx.store.prune_events(max_rows=1, max_days=7)
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(1))
        reset = ws.receive_json()
    assert reset["type"] == "sync.reset" and reset["seq"] == ctx.store.event_bounds()[1]


def test_closing_the_socket_unsubscribes(client, device, ctx):
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(ctx.store.event_bounds()[1]))
        client.portal.call(ctx.bus.publish, "test.ping", {})
        ws.receive_json()
        assert ctx.bus.subscriber_count == 1
    assert ctx.bus.subscriber_count == 0


def test_revoked_device_is_disconnected(client, device, ctx):
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(ctx.store.event_bounds()[1]))
        ctx.store.revoke_device("test-phone")
        with pytest.raises(WebSocketDisconnect) as closed:
            ws.receive_json()
    assert closed.value.code == 4403


def close_code(client, headers, send=lambda ws: None):
    with client.websocket_connect(URL, headers=headers) as ws:
        send(ws)
        with pytest.raises(WebSocketDisconnect) as closed:
            while True:
                ws.receive_json()
    return closed.value.code


def test_hello_timeout_is_closed_4400(client, device, ctx, monkeypatch):
    monkeypatch.setattr(events_module, "HELLO_TIMEOUT_SECONDS", 0.2)
    assert close_code(client, device["headers"]) == 4400
    assert ctx.bus.subscriber_count == 0


@pytest.mark.parametrize("raw", [
    '{"type":"hello","data":{"last_seq":Infinity}}',
    '{"type":"hello","data":{"last_seq":-1}}',
    '{"type":"hello","data":{"last_seq":"3"}}',
    '{"type":"hello","data":{"last_seq":true}}',
    '{"type":"hello","data":{"last_seq":null}}',
    '{"type":"hello","data":{"last_seq":1.5}}',
])
def test_invalid_last_seq_is_closed_4400(client, device, ctx, raw):
    ctx.store.append_event("x", {})
    assert close_code(client, device["headers"], lambda ws: ws.send_text(raw)) == 4400
    assert ctx.bus.subscriber_count == 0


def test_device_revoked_at_connect_is_closed_4403(client, device, ctx):
    ctx.store.revoke_device("test-phone")
    assert close_code(client, device["headers"]) == 4403
    assert ctx.bus.subscriber_count == 0


def test_revocation_during_a_long_replay_closes_4403(client, device, ctx, monkeypatch):
    for i in range(50):
        ctx.store.append_event("x", {"i": i})
    clock = [1000.0]
    monkeypatch.setattr(events_module, "time", types.SimpleNamespace(monotonic=lambda: clock[0]))
    real_replay = ctx.bus.replay

    def replay_after_revocation(last_seq):
        backlog = real_replay(last_seq)
        ctx.store.revoke_device("test-phone")
        clock[0] += 1000.0  # the next recheck is due
        return backlog

    monkeypatch.setattr(ctx.bus, "replay", replay_after_revocation)
    received = 0
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(0))
        with pytest.raises(WebSocketDisconnect) as closed:
            while True:
                ws.receive_json()
                received += 1
    assert closed.value.code == 4403
    assert 1 <= received < 50


def test_queue_overflow_is_closed_4408(client, device, ctx, monkeypatch):
    ctx.bus._queue_size = 3
    real_read_hello = events_module.read_hello

    async def flood_after_hello(websocket):
        last_seq = await real_read_hello(websocket)
        for i in range(6):
            ctx.bus.publish("flood", {"i": i})
        return last_seq

    monkeypatch.setattr(events_module, "read_hello", flood_after_hello)
    assert close_code(client, device["headers"], lambda ws: ws.send_json(hello(0))) == 4408
    assert ctx.bus.subscriber_count == 0


def test_events_between_subscribe_and_replay_arrive_once_in_order(client, device, ctx, monkeypatch):
    for i in range(3):
        ctx.store.append_event("x", {"i": i})
    real_read_hello = events_module.read_hello

    async def publish_during_hello(websocket):
        last_seq = await real_read_hello(websocket)
        ctx.bus.publish("mid", {"n": 1})
        ctx.bus.publish("mid", {"n": 2})
        return last_seq

    monkeypatch.setattr(events_module, "read_hello", publish_during_hello)
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(1))
        seqs = [ws.receive_json()["seq"] for _ in range(4)]
        client.portal.call(ctx.bus.publish, "live", {})
        seqs.append(ws.receive_json()["seq"])
    assert seqs == [2, 3, 4, 5, 6]


def test_live_event_arrives_after_sync_reset(client, device, ctx):
    for i in range(5):
        ctx.store.append_event("x", {"i": i})
    ctx.store.prune_events(max_rows=1, max_days=7)
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json(hello(1))
        assert ws.receive_json()["type"] == "sync.reset"
        live = client.portal.call(ctx.bus.publish, "live", {})
        assert ws.receive_json() == live
