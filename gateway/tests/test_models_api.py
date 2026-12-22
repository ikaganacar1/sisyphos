import asyncio
import json
import sqlite3
import time

import httpx
import pytest
from fastapi.testclient import TestClient

from sisyphos_gateway.api import create_app
from sisyphos_gateway.store import ALL_DEVICES
from sisyphos_gateway.upstream import Upstream, UpstreamError
from tests.certs import auth_headers, make_cert
from tests.helpers import new_conversation


def wait_for(condition, timeout=3.0):
    deadline = time.monotonic() + timeout
    while not condition():
        assert time.monotonic() < deadline, "condition not met in time"
        time.sleep(0.01)


def model_states(ctx, name=None):
    return [e["data"]["state"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES)
            if e["type"] == "model.state" and (name is None or e["data"]["name"] == name)]


@pytest.fixture
def slow_actions(monkeypatch):
    """Panel calls that take a moment; records every call."""
    calls = []

    async def slow(self, action, model):
        calls.append((action, model))
        await asyncio.sleep(0.4)

    monkeypatch.setattr(Upstream, "model_action", slow)
    return calls


def test_list_models(client, device):
    body = client.get("/api/v1/models", headers=device["headers"]).json()
    assert [m["name"] for m in body["items"]] == ["muse-fast", "qwen3.8-27b"]
    assert (body["default_text"], body["default_vision"]) == ("muse-fast", "qwen3.8-27b")


def test_load_model_runs_in_background(client, device, fake, ctx):
    response = client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    assert response.status_code == 202
    wait_for(lambda: model_states(ctx)[-1:] == ["ready"])
    assert ("load", "qwen3.8-27b") in fake.actions
    assert model_states(ctx) == ["loading", "ready"]


def test_unload_publishes_unloading_then_unloaded(client, device, fake, ctx):
    assert client.post("/api/v1/models/muse-fast/unload", headers=device["headers"]).status_code == 202
    wait_for(lambda: model_states(ctx)[-1:] == ["unloaded"])
    assert model_states(ctx) == ["unloading", "unloaded"]


def test_failed_action_ends_with_failed(client, device, ctx):
    async def refuse(action, model):
        raise UpstreamError("model_action_failed", "Panel reddetti.", 500)

    ctx.upstream.model_action = refuse
    client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    wait_for(lambda: model_states(ctx)[-1:] == ["failed"])
    failed = [e["data"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["data"]["state"] == "failed"][0]
    assert failed["message"] == "Panel reddetti."


def test_unexpected_error_ends_with_failed(client, device, ctx):
    async def explode(action, model):
        raise RuntimeError("beklenmedik")

    ctx.upstream.model_action = explode
    client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    wait_for(lambda: model_states(ctx)[-1:] == ["failed"])
    failed = [e["data"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["data"]["state"] == "failed"][0]
    assert failed["message"] == "Beklenmeyen bir hata oluştu."


def test_unknown_model_and_action(client, device):
    assert client.post("/api/v1/models/nope/load", headers=device["headers"]).status_code == 404
    assert client.post("/api/v1/models/muse-fast/restart", headers=device["headers"]).status_code == 404


def test_model_actions_are_refused_while_a_model_generates(client, device, fake, ctx):
    fake.delay = 0.3
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = client.post(f"/api/v1/conversations/{conversation['id']}/messages",
                         json={"client_msg_id": "msg-0001", "text": "Selam"}, headers=headers).json()["run_id"]
    wait_for(lambda: client.get(f"/api/v1/runs/{run_id}", headers=headers).json()["stage"] == "generating")
    events_before = len(ctx.store.events_after(0, device_id=ALL_DEVICES))
    load_other = client.post("/api/v1/models/qwen3.8-27b/load", headers=headers)
    assert (load_other.status_code, load_other.json()["error"]["code"]) == (409, "model_busy")
    assert "meşgul" in load_other.json()["error"]["message"]
    assert fake.actions == []
    assert [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES)[events_before:] if e["type"] == "model.state"] == []
    client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers)


def test_unload_of_the_generating_model_is_refused(client, device, fake, ctx):
    fake.delay = 0.3
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = client.post(f"/api/v1/conversations/{conversation['id']}/messages",
                         json={"client_msg_id": "msg-0001", "text": "Selam"}, headers=headers).json()["run_id"]
    wait_for(lambda: client.get(f"/api/v1/runs/{run_id}", headers=headers).json()["stage"] == "generating")
    events_before = len(ctx.store.events_after(0, device_id=ALL_DEVICES))
    refused = client.post("/api/v1/models/muse-fast/unload", headers=headers)
    assert (refused.status_code, refused.json()["error"]["code"]) == (409, "model_busy")
    assert refused.json()["error"]["message"] == "muse-fast şu an cevap üretiyor. Bitince tekrar deneyin."
    assert fake.actions == []
    assert [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES)[events_before:] if e["type"] == "model.state"] == []
    client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers)


def test_accepted_unload_waits_for_a_run_admitted_in_the_gap(client, ctx, fake):
    from sisyphos_gateway.routes.models import perform

    async def scenario():
        gate = ctx.runs.gate
        async with gate.slot("muse-fast"):  # a run admitted after the pre-check passed
            task = asyncio.create_task(perform(ctx, "unload", "muse-fast"))
            await asyncio.sleep(0.05)
            assert fake.actions == []
            assert not task.done()
        await asyncio.wait_for(task, 3)

    client.portal.call(scenario)
    assert fake.actions == [("unload", "muse-fast")]
    assert model_states(ctx) == ["queued", "unloading", "unloaded"]


def test_second_action_while_one_runs_is_refused(client, device, ctx, slow_actions):
    headers = device["headers"]
    first = client.post("/api/v1/models/qwen3.8-27b/load", headers=headers)
    second = client.post("/api/v1/models/qwen3.8-27b/load", headers=headers)
    other = client.post("/api/v1/models/muse-fast/unload", headers=headers)
    assert (first.status_code, second.status_code, other.status_code) == (202, 409, 409)
    assert second.json()["error"] == {"code": "model_busy", "message": "Başka bir model işlemi sürüyor."}
    wait_for(lambda: model_states(ctx)[-1:] == ["ready"])
    assert slow_actions == [("load", "qwen3.8-27b")]
    assert model_states(ctx) == ["loading", "ready"]  # the refusals published nothing
    assert client.post("/api/v1/models/qwen3.8-27b/unload", headers=headers).status_code == 202


def test_shutdown_during_a_load_ends_with_failed(settings, fake, monkeypatch):
    async def forever(self, action, model):
        await asyncio.sleep(60)

    monkeypatch.setattr(Upstream, "model_action", forever)
    cert = make_cert("q-phone")
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as test_client:
        app.state.ctx.store.add_device("q-phone", cert["sha256"], cert["serial"])
        test_client.post("/api/v1/models/qwen3.8-27b/load", headers=auth_headers(cert))
        wait_for(lambda: "loading" in model_states(app.state.ctx))
    rows = sqlite3.connect(settings.db_path).execute("select data from events where type = 'model.state'").fetchall()
    events = [json.loads(r[0]) for r in rows]
    assert events[-1]["state"] == "failed" and events[-1]["message"] == "Gateway kapandı."


def test_model_routes_require_a_paired_device(client):
    assert client.get("/api/v1/models").status_code == 401
    assert client.post("/api/v1/models/muse-fast/unload").status_code == 401
    assert client.get("/api/v1/monitor/snapshot").status_code == 401


def test_monitor_snapshot(client, device, ctx):
    client.portal.call(ctx.monitor.tick)
    snapshot = client.get("/api/v1/monitor/snapshot", headers=device["headers"]).json()
    assert snapshot["router_online"] is True and snapshot["gpus"][0]["index"] == 0


@pytest.mark.anyio
async def test_model_action_has_a_long_timeout():
    seen = []

    def handler(request):
        seen.append(request.extensions["timeout"])
        return httpx.Response(200, json={"ok": True})

    upstream = Upstream("http://panel", transport=httpx.MockTransport(handler))
    await upstream.model_action("load", "muse-fast")
    await upstream.aclose()
    assert seen[0]["read"] == 1800 and seen[0]["connect"] == 4


def test_models_report_state_in_the_event_vocabulary(client, device, fake):
    fake.states["qwen3.8-27b"] = "starting"
    fake.states["muse-fast"] = "stopping"
    body = client.get("/api/v1/models", headers=device["headers"]).json()
    items = body["items"] if isinstance(body, dict) else body
    states = {m["name"]: m["state"] for m in items}
    assert states["qwen3.8-27b"] == "loading" and states["muse-fast"] == "unloading"


def test_monitor_snapshot_before_the_first_tick(client, device):
    response = client.get("/api/v1/monitor/snapshot", headers=device["headers"])
    assert response.status_code == 200 and response.json()["sampled_at"] is None


def test_rest_502_never_carries_raw_upstream_text(client, device, fake):
    fake.online = False
    response = client.get("/api/v1/models", headers=device["headers"])
    assert response.status_code == 502
    assert "llama-swap" not in response.text


@pytest.mark.parametrize("code", ["upstream_timeout", "upstream_unreachable"])
def test_load_timeout_with_a_ready_model_is_not_a_failure(client, device, fake, ctx, monkeypatch, code):
    async def timed_out(self, action, model):
        fake.states[model] = "ready"
        raise UpstreamError(code, "x")

    monkeypatch.setattr(Upstream, "model_action", timed_out)
    assert client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"]).status_code == 202
    wait_for(lambda: model_states(ctx)[-1:] in (["ready"], ["failed"]))
    assert model_states(ctx) == ["loading", "ready"]


def test_load_timeout_with_a_model_still_loading_fails(client, device, fake, ctx, monkeypatch):
    async def timed_out(self, action, model):
        raise UpstreamError("upstream_timeout", "x")

    monkeypatch.setattr(Upstream, "model_action", timed_out)
    client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    wait_for(lambda: model_states(ctx)[-1:] == ["failed"])


def test_load_timeout_with_a_model_still_loading_publishes_loading(client, device, fake, ctx, monkeypatch):
    async def timed_out(self, action, model):
        fake.states[model] = "loading"
        raise UpstreamError("upstream_timeout", "x")

    monkeypatch.setattr(Upstream, "model_action", timed_out)
    client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    wait_for(lambda: model_states(ctx) == ["loading"])
    time.sleep(0.1)
    assert model_states(ctx) == ["loading"]  # no `failed`, and the pending `loading` is not repeated


def test_cancel_during_the_load_timeout_recheck_still_publishes_failed(settings, fake, monkeypatch):
    async def timed_out(self, action, model):
        raise UpstreamError("upstream_timeout", "x")

    async def hang(self, name):
        await asyncio.sleep(60)

    monkeypatch.setattr(Upstream, "model_action", timed_out)
    monkeypatch.setattr("sisyphos_gateway.models.ModelCatalog.state_of", hang)
    cert = make_cert("r-phone")
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as test_client:
        app.state.ctx.store.add_device("r-phone", cert["sha256"], cert["serial"])
        test_client.post("/api/v1/models/qwen3.8-27b/load", headers=auth_headers(cert))
        time.sleep(0.3)
    rows = sqlite3.connect(settings.db_path).execute("select data from events where type = 'model.state'").fetchall()
    events = [json.loads(r[0]) for r in rows]
    assert events[-1]["state"] == "failed" and events[-1]["message"] == "Gateway kapandı."


def test_load_503_with_a_ready_model_publishes_only_ready(client, device, fake, ctx):
    fake.action_fail_status = 503
    fake.states["qwen3.8-27b"] = "ready"
    assert client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"]).status_code == 202
    wait_for(lambda: model_states(ctx)[-1:] in (["ready"], ["failed"]))
    time.sleep(0.1)
    assert model_states(ctx) == ["loading", "ready"]


def test_load_503_with_a_loading_model_is_followed_until_ready(client, device, fake, ctx, monkeypatch):
    from sisyphos_gateway.models import ModelCatalog
    real = ModelCatalog.settle

    async def quick(self, bus, name, **kw):
        return await real(self, bus, name, timeout_s=5, interval_s=0.01)

    monkeypatch.setattr(ModelCatalog, "settle", quick)
    fake.action_fail_status = 503
    fake.states["qwen3.8-27b"] = "loading"
    fake.loading_items = [{"model": "qwen3.8-27b", "state": "starting", "stage": "KV belleği", "elapsed_s": 5,
                           "started_at": time.time()}]
    client.post("/api/v1/models/qwen3.8-27b/load", headers=device["headers"])
    wait_for(lambda: model_states(ctx)[-1:] == ["loading"])
    time.sleep(0.1)
    assert model_states(ctx) == ["loading"]  # the pending `loading` is not repeated after the 503
    # a second manual action is still refused while the panel is loading
    assert client.post("/api/v1/models/qwen3.8-27b/unload", headers=device["headers"]).status_code == 409
    fake.states["qwen3.8-27b"] = "ready"
    wait_for(lambda: model_states(ctx)[-1:] == ["ready"])
    assert model_states(ctx) == ["loading", "ready"]
    stages = [e["data"]["stage"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "model.loading"]
    assert stages == ["KV belleği"]  # one loading watcher, not two


def test_models_report_the_tools_capability(settings, fake):
    settings.capabilities_file.write_text(
        "default_text: muse-fast\ndefault_vision: qwen3.8-27b\nmodels:\n  muse-fast:\n    tools: true\n"
        "    tools_verified: true\n  qwen3.8-27b:\n    vision: true\n    verified: true\n")
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    cert = make_cert("tools-phone")
    with TestClient(app) as test_client:
        test_client.app.state.ctx.store.add_device("tools-phone", cert["sha256"], cert["serial"])
        items = {m["name"]: m for m in test_client.get("/api/v1/models", headers=auth_headers(cert)).json()["items"]}
    assert items["muse-fast"]["capabilities"]["tools"] is True and items["muse-fast"]["tools_verified"] is True
    assert items["qwen3.8-27b"]["capabilities"]["tools"] is False
    assert items["qwen3.8-27b"]["tools_verified"] is False
