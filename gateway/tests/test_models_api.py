import time

from tests.helpers import new_conversation


def test_list_models(client, device):
    body = client.get("/api/v1/models", headers=device["headers"]).json()
    assert [m["name"] for m in body["items"]] == ["muse-fast", "qwen3.8-27b"]
    assert (body["default_text"], body["default_vision"]) == ("muse-fast", "qwen3.8-27b")


def test_load_model_runs_in_background(client, device, fake, ctx):
    response = client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    assert response.status_code == 202
    deadline = time.monotonic() + 2
    while ("load", "qwen3.8-27b") not in fake.actions and time.monotonic() < deadline:
        time.sleep(0.01)
    time.sleep(0.05)
    states = [e["data"]["state"] for e in ctx.store.events_after(0) if e["type"] == "model.state"]
    assert states == ["loading", "ready"]


def test_unknown_model_and_action(client, device):
    assert client.post("/api/v1/models/nope/load", headers=device["headers"]).status_code == 404
    assert client.post("/api/v1/models/muse-fast/restart", headers=device["headers"]).status_code == 404


def test_model_actions_are_refused_while_a_model_generates(client, device, fake):
    fake.delay = 0.3
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = client.post(f"/api/v1/conversations/{conversation['id']}/messages",
                         json={"client_msg_id": "msg-0001", "text": "Selam"}, headers=headers).json()["run_id"]
    deadline = time.monotonic() + 2
    while client.get(f"/api/v1/runs/{run_id}", headers=headers).json()["stage"] != "generating":
        assert time.monotonic() < deadline
        time.sleep(0.01)
    load_other = client.post("/api/v1/models/qwen3.8-27b/load", headers=headers)
    unload_busy = client.post("/api/v1/models/muse-fast/unload", headers=headers)
    assert (load_other.status_code, load_other.json()["error"]["code"]) == (409, "model_busy")
    assert unload_busy.status_code == 409
    assert fake.actions == []
    client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers)


def test_monitor_snapshot(client, device, ctx):
    client.portal.call(ctx.monitor.tick)
    snapshot = client.get("/api/v1/monitor/snapshot", headers=device["headers"]).json()
    assert snapshot["router_online"] is True and snapshot["gpus"][0]["index"] == 0
