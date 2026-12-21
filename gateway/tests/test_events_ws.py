import pytest
from starlette.websockets import WebSocketDisconnect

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
