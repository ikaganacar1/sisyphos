import io
import time

import httpx
from fastapi.testclient import TestClient
from PIL import Image

import asyncio

import pytest

from sisyphos_gateway.api import create_app
from sisyphos_gateway.runs import answered_turns
from sisyphos_gateway.errors import ApiError
from sisyphos_gateway.store import ALL_DEVICES, Store
from tests.helpers import new_conversation, wait_run


def send(client, headers, conversation_id, client_msg_id="msg-0001", **body):
    payload = {"client_msg_id": client_msg_id, "text": "Selam", **body}
    return client.post(f"/api/v1/conversations/{conversation_id}/messages", json=payload, headers=headers)


def run_for(client, headers, **conversation):
    created = new_conversation(client, headers, **conversation)
    return wait_run(client, headers, send(client, headers, created["id"]).json()["run_id"])


def failed_job(started_at: float) -> dict:
    return {"model": "qwen3.8-27b", "state": "failed", "stage": "Başlatma başarısız", "elapsed_s": 3,
            "started_at": started_at}


def test_message_streams_and_persists(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    response = send(client, headers, conversation["id"])
    assert response.status_code == 202
    run = wait_run(client, headers, response.json()["run_id"])
    assert (run["state"], run["text_so_far"], run["error"]) == ("done", "Merhaba!", None)
    detail = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()
    assert [(m["role"], m["status"]) for m in detail["messages"]] == [("user", "done"), ("assistant", "done")]
    assert detail["conversation"]["title"] == "Selam"
    assert fake.requests[-1]["model"] == "muse-fast"
    assert fake.requests[-1]["messages"][-1] == {"role": "user", "content": "Selam"}


def test_same_client_msg_id_is_idempotent(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"]).json()
    wait_run(client, headers, first["run_id"])
    assert send(client, headers, conversation["id"]).json() == first
    assert len(fake.requests) == 1


def test_same_client_msg_id_with_other_text_conflicts(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    wait_run(client, headers, send(client, headers, conversation["id"]).json()["run_id"])
    response = send(client, headers, conversation["id"], text="Başka bir şey")
    assert response.status_code == 409 and response.json()["error"]["code"] == "idempotency_conflict"


def test_retry_does_not_depend_on_the_model_check(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"], model="muse-fast").json()
    wait_run(client, headers, first["run_id"])
    fake.models = []  # the panel no longer lists any model
    assert send(client, headers, conversation["id"], model="muse-fast").json() == first


def test_history_is_sent_with_the_next_message(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    wait_run(client, headers, send(client, headers, conversation["id"], "msg-0001").json()["run_id"])
    wait_run(client, headers, send(client, headers, conversation["id"], "msg-0002", text="Nasılsın?").json()["run_id"])
    roles = [(m["role"], m["content"]) for m in fake.requests[-1]["messages"][1:]]
    assert roles == [("user", "Selam"), ("assistant", "Merhaba!"), ("user", "Nasılsın?")]


def test_runs_in_one_conversation_are_serialised(client, device, fake):
    fake.delay = 0.05
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"], "msg-0001", text="Birinci").json()
    second = send(client, headers, conversation["id"], "msg-0002", text="İkinci").json()
    wait_run(client, headers, first["run_id"])
    wait_run(client, headers, second["run_id"])
    assert [m["content"] for m in fake.requests[0]["messages"][1:]] == ["Birinci"]
    assert [m["content"] for m in fake.requests[1]["messages"][1:]] == ["Birinci", "Merhaba!", "İkinci"]


def test_busy_upstream_is_retried(client, device, fake):
    fake.busy_times = 2
    run = run_for(client, device["headers"])
    assert run["state"] == "done" and len(fake.requests) == 3


def test_busy_upstream_gives_up(client, device, fake):
    fake.busy_times = 10
    run = run_for(client, device["headers"])
    assert run["state"] == "error" and run["error"]["code"] == "upstream_busy"


def test_model_error_is_reported(client, device, fake):
    fake.fail_with = (500, "CUDA out of memory")
    run = run_for(client, device["headers"])
    assert run["error"]["code"] == "model_error"


def test_failed_cold_start_is_a_load_failure(client, device, fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    fake.fail_with = (502, "Model başlatılamadı")
    fake.loading_items = [failed_job(time.time())]
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["error"]["code"] == "model_load_failed"


def test_cold_start_error_without_a_failed_load_stays_a_model_error(client, device, fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    fake.fail_with = (502, "llama-swap servisine erişilemiyor.")
    fake.loading_items = [failed_job(time.time() - 100)]  # an older load, not this one
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["error"]["code"] == "model_error"


def test_reasoning_only_reply_is_an_empty_completion(client, device, fake):
    fake.reasoning = ["Düşünüyorum"]
    fake.reply = []
    run = run_for(client, device["headers"])
    assert run["state"] == "error" and run["error"]["code"] == "empty_completion"


def test_interrupted_stream_keeps_partial_text(client, device, fake):
    fake.cut_after = 2
    run = run_for(client, device["headers"])
    assert (run["state"], run["error"]["code"], run["text_so_far"]) == ("error", "stream_interrupted", "Merhaba")


def test_cancel_running_run(client, device, fake):
    fake.delay = 0.5
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = send(client, headers, conversation["id"]).json()["run_id"]
    time.sleep(0.1)
    assert client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers).json() == {"ok": True}
    assert wait_run(client, headers, run_id)["state"] == "cancelled"
    again = client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers)
    assert again.status_code == 409 and again.json()["error"]["code"] == "run_finished"


def test_cancel_before_the_task_starts(client, device, ctx):
    conversation = ctx.store.create_conversation()
    owner = ctx.store.list_devices()[0]

    async def submit_and_cancel():
        ids = await ctx.runs.submit(conversation=conversation, device=owner, client_msg_id="msg-0001",
                                    text="Selam", model=None, web=False, attachment_ids=[])
        run_id = ids["run_id"]
        assert ctx.runs.cancel(run_id) is True  # no await since create_task: the task has not run yet
        return run_id

    run_id = client.portal.call(submit_and_cancel)
    assert wait_run(client, device["headers"], run_id)["state"] == "cancelled"
    assert ctx.runs.active_count == 0
    assert [e["type"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES)].count("run.error") == 1


def test_unknown_attachment_is_rejected(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    response = send(client, headers, conversation["id"], attachments=["NOPE"])
    assert response.status_code == 404 and response.json()["error"]["code"] == "upload_not_found"


def test_unknown_model_is_rejected(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    response = send(client, headers, conversation["id"], model="does-not-exist")
    assert response.status_code == 404 and response.json()["error"]["code"] == "model_not_found"


def test_photo_switches_to_vision_model(client, device, fake, ctx):
    headers = device["headers"]
    image = io.BytesIO()
    Image.new("RGB", (20, 20), "blue").save(image, "JPEG")
    path = ctx.settings.uploads_dir / "U1.jpg"
    path.write_bytes(image.getvalue())
    ctx.store.add_upload(upload_id="U1", device_id=ctx.store.list_devices()[0]["id"], kind="image",
                         mime="image/jpeg", path=str(path), size=path.stat().st_size, text=None,
                         meta={"name": "a.jpg"})
    conversation = new_conversation(client, headers)
    run = wait_run(client, headers, send(client, headers, conversation["id"], attachments=["U1"]).json()["run_id"])
    assert run["state"] == "done" and run["model"] == "qwen3.8-27b"
    content = fake.requests[-1]["messages"][-1]["content"]
    assert content[1]["image_url"]["url"].startswith("data:image/jpeg;base64,")


def test_interrupted_runs_are_marked_on_startup(settings, fake):
    store = Store(settings.db_path)
    conversation = store.create_conversation()
    user = store.add_message(conversation["id"], "user", "soru")
    assistant = store.add_message(conversation["id"], "assistant", "yarım", status="pending")
    run = store.create_run(conversation_id=conversation["id"], user_message_id=user["id"],
                           assistant_message_id=assistant["id"], model="muse-fast", web=False)
    store.close()
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app):
        saved = app.state.ctx.store.get_run(run["id"])
        assert (saved["state"], saved["error_code"]) == ("error", "gateway_restarted")
        assert app.state.ctx.store.get_message(assistant["id"])["text"] == "yarım"


# --- review fixes -----------------------------------------------------------------------------------------------

def msg(role, text, status="done"):
    return {"role": role, "text": text, "status": status}


def test_answered_turns_keeps_only_complete_pairs():
    pairs = [msg("user", "a"), msg("assistant", "A"), msg("user", "b"), msg("assistant", "", "error"),
             msg("user", "c"), msg("assistant", "C", "cancelled"), msg("user", "d"), msg("assistant", "D")]
    assert [m["text"] for m in answered_turns(pairs)] == ["a", "A", "d", "D"]
    assert answered_turns([msg("assistant", "orphan"), msg("user", "a"), msg("assistant", "A")]) == [
        msg("user", "a"), msg("assistant", "A")]
    assert answered_turns([msg("user", "a"), msg("assistant", "", "done")]) == []
    assert answered_turns([msg("user", "a")]) == []
    assert answered_turns([]) == []


def test_history_after_a_failed_run_has_no_dangling_user_turn(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    fake.cut_after = 1
    failed = wait_run(client, headers, send(client, headers, conversation["id"], "msg-0001", text="bir").json()["run_id"])
    assert failed["error"]["code"] == "stream_interrupted"
    fake.cut_after = None
    wait_run(client, headers, send(client, headers, conversation["id"], "msg-0002", text="iki").json()["run_id"])
    assert [(m["role"], m["content"]) for m in fake.requests[-1]["messages"][1:]] == [("user", "iki")]
    assert fake.requests[-1]["messages"][0]["role"] == "system"


def test_history_after_success_then_failure_keeps_the_answered_turn(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    wait_run(client, headers, send(client, headers, conversation["id"], "msg-0001", text="bir").json()["run_id"])
    fake.cut_after = 1
    wait_run(client, headers, send(client, headers, conversation["id"], "msg-0002", text="x").json()["run_id"])
    fake.cut_after = None
    wait_run(client, headers, send(client, headers, conversation["id"], "msg-0003", text="iki").json()["run_id"])
    assert [(m["role"], m["content"]) for m in fake.requests[-1]["messages"][1:]] == [
        ("user", "bir"), ("assistant", "Merhaba!"), ("user", "iki")]


def run_deltas(ctx, run_id):
    return "".join(e["data"]["text"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES)
                   if e["type"] == "run.delta" and e["data"]["run_id"] == run_id)


def test_cancel_mid_stream_flushes_buffered_text(client, device, ctx):
    async def endless(payload, info, on_open=None):  # the in-process fake cannot stream incrementally, so stall by hand
        for piece in ("Mer", "ha", "ba"):
            yield piece
        await asyncio.sleep(30)

    ctx.runs._upstream.chat_stream = endless
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = send(client, headers, conversation["id"]).json()["run_id"]
    time.sleep(0.3)  # all three pieces arrived within one 100 ms flush window, so they are still buffered
    assert run_deltas(ctx, run_id) == ""
    client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers)
    run = wait_run(client, headers, run_id)
    assert (run["state"], run["text_so_far"]) == ("cancelled", "Merhaba")
    assert run_deltas(ctx, run_id) == "Merhaba"


def test_failing_finish_does_not_strand_the_run(client, device, ctx):
    original = ctx.runs._finish
    calls = []

    def flaky(*args, **kwargs):
        calls.append(args[1:3])
        if len(calls) <= 2:
            raise RuntimeError("disk gone")
        return original(*args, **kwargs)

    ctx.runs._finish = flaky
    run = run_for(client, device["headers"])
    assert run["state"] == "error" and run["error"]["code"] == "internal_error"
    assert ctx.runs.active_count == 0


def test_unknown_model_state_skips_the_loading_stage(client, device, fake, ctx):
    fake.fail_paths = {"/api/status"}
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run = wait_run(client, headers, send(client, headers, conversation["id"], model="qwen3.8-27b").json()["run_id"])
    assert run["state"] == "done"
    stages = [e["data"]["stage"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.status"]
    assert "loading_model" not in stages


def test_deleting_a_conversation_cancels_its_runs(client, device, fake, ctx):
    fake.delay = 0.5
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    other = new_conversation(client, headers)
    run_id = send(client, headers, conversation["id"]).json()["run_id"]
    other_run = send(client, headers, other["id"], "msg-0002").json()["run_id"]
    time.sleep(0.1)
    started = time.monotonic()
    assert client.delete(f"/api/v1/conversations/{conversation['id']}", headers=headers).status_code == 204
    assert wait_run(client, headers, run_id)["state"] == "cancelled"
    assert time.monotonic() - started < 0.4  # the 1.5 s stream was not read to the end
    assert wait_run(client, headers, other_run)["state"] == "done"


def test_submit_into_a_conversation_deleted_while_awaiting(client, device, ctx):
    conversation = ctx.store.create_conversation()
    owner = ctx.store.list_devices()[0]
    original = ctx.runs._catalog.exists

    async def exists_then_delete(name):
        ctx.store.delete_conversation(conversation["id"])
        return await original(name)

    ctx.runs._catalog.exists = exists_then_delete

    async def go():
        with pytest.raises(ApiError) as caught:
            await ctx.runs.submit(conversation=conversation, device=owner, client_msg_id="msg-0001", text="x",
                                  model="muse-fast", web=False, attachment_ids=[])
        return caught.value.code

    assert client.portal.call(go) == "conversation_not_found"


def test_concurrent_submits_with_one_client_msg_id_make_one_run(client, device, ctx, fake):
    conversation = ctx.store.create_conversation()
    owner = ctx.store.list_devices()[0]

    async def go():
        return await asyncio.gather(*[ctx.runs.submit(conversation=conversation, device=owner,
                                                      client_msg_id="same-id-01", text="x", model="muse-fast",
                                                      web=False, attachment_ids=[]) for _ in range(5)])

    results = client.portal.call(go)
    assert len({tuple(sorted(r.items())) for r in results}) == 1
    wait_run(client, device["headers"], results[0]["run_id"])
    assert len(fake.requests) == 1


def test_cancel_while_waiting_on_the_gate(client, device, ctx, fake):
    fake.delay = 0.3
    headers = device["headers"]
    first, second = new_conversation(client, headers), new_conversation(client, headers)
    run_a = send(client, headers, first["id"], "msg-0001").json()["run_id"]
    run_b = send(client, headers, second["id"], "msg-0002", model="qwen3.8-27b").json()["run_id"]
    time.sleep(0.1)
    assert client.get(f"/api/v1/runs/{run_b}", headers=headers).json()["state"] == "queued"
    client.post(f"/api/v1/runs/{run_b}/cancel", headers=headers)
    assert wait_run(client, headers, run_b)["state"] == "cancelled"
    assert wait_run(client, headers, run_a)["state"] == "done"
    assert ctx.runs.gate.busy_model is None and ctx.runs.active_count == 0


def test_cancel_during_the_retry_sleep(client, device, ctx, fake):
    ctx.runs._settings = type("S", (), {"busy_retry_limit": 5, "busy_retry_seconds": 30})()
    fake.busy_times = 10
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run_id = send(client, headers, conversation["id"]).json()["run_id"]
    time.sleep(0.2)
    client.post(f"/api/v1/runs/{run_id}/cancel", headers=headers)
    assert wait_run(client, headers, run_id, 2)["state"] == "cancelled"
    assert ctx.runs.gate.busy_model is None


def test_oversized_turn_reports_context_too_large(client, device, ctx, fake):
    owner = ctx.store.list_devices()[0]
    path = ctx.settings.uploads_dir / "BIG.txt"
    path.write_text("x")
    ctx.store.add_upload(upload_id="BIG", device_id=owner["id"], kind="text", mime="text/plain", path=str(path),
                         size=1, text="kelime " * 20_000, meta={"name": "big.txt"})
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run = wait_run(client, headers, send(client, headers, conversation["id"], attachments=["BIG"]).json()["run_id"])
    assert run["state"] == "error" and run["error"]["code"] == "context_too_large"
    assert fake.requests == [] and ctx.runs.gate.busy_model is None


def test_shutdown_with_a_run_in_flight_is_gateway_restarted(settings, fake):
    from tests.certs import auth_headers, make_cert
    fake.delay = 1
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as test_client:
        cert = make_cert("p")
        app.state.ctx.store.add_device("p", cert["sha256"], cert["serial"])
        headers = auth_headers(cert)
        conversation = new_conversation(test_client, headers)
        run_id = send(test_client, headers, conversation["id"]).json()["run_id"]
        time.sleep(0.3)
    store = Store(settings.db_path)
    try:
        saved = store.get_run(run_id)
        assert (saved["state"], saved["error_code"]) == ("error", "gateway_restarted")
    finally:
        store.close()


IDS = {"run_id", "user_message_id", "assistant_message_id"}


def events_of(ctx, *types):
    return [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] in types]


class FailingSearch:
    async def gather(self, text, history, model, on_stage):
        raise RuntimeError("searxng down")


def test_run_endpoints_require_a_client_certificate(client, device):
    created = new_conversation(client, device["headers"])
    run_id = send(client, device["headers"], created["id"]).json()["run_id"]
    assert client.get(f"/api/v1/runs/{run_id}").status_code == 401
    assert client.post(f"/api/v1/runs/{run_id}/cancel").status_code == 401


def test_post_and_run_view_carry_explicit_message_ids(client, device, ctx):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    assert set(ids) == IDS
    run = wait_run(client, headers, ids["run_id"])
    assert "message_id" not in run
    assert (run["user_message_id"], run["assistant_message_id"]) == (ids["user_message_id"],
                                                                      ids["assistant_message_id"])
    detail = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()
    assert [m["id"] for m in detail["messages"]] == [ids["user_message_id"], ids["assistant_message_id"]]


def test_every_run_event_carries_run_and_assistant_message_ids(client, device, ctx, fake):
    fake.fail_with = None
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"], web=True).json()
    wait_run(client, headers, ids["run_id"])
    events = events_of(ctx, "run.status", "run.sources", "run.delta", "run.done", "run.error")
    assert {e["type"] for e in events} >= {"run.status", "run.delta", "run.done"}
    for event in events:
        assert event["data"]["run_id"] == ids["run_id"], event
        assert event["data"]["assistant_message_id"] == ids["assistant_message_id"], event
        assert "message_id" not in event["data"]


def test_run_error_event_carries_assistant_message_id(client, device, ctx, fake):
    fake.fail_with = (500, "CUDA out of memory")
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    wait_run(client, headers, ids["run_id"])
    (event,) = events_of(ctx, "run.error")
    assert event["data"]["assistant_message_id"] == ids["assistant_message_id"]
    assert event["data"]["run_id"] == ids["run_id"]


def test_replay_after_the_conversation_was_deleted_returns_the_original_ids(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"]).json()
    wait_run(client, headers, first["run_id"])
    assert client.delete(f"/api/v1/conversations/{conversation['id']}", headers=headers).status_code == 204
    replay = send(client, headers, conversation["id"])
    assert replay.status_code == 202 and replay.json() == first
    other = send(client, headers, conversation["id"], text="Başka")
    assert other.status_code == 409 and other.json()["error"]["code"] == "idempotency_conflict"
    assert send(client, headers, conversation["id"], "msg-0002").status_code == 404


def test_messages_know_their_run_and_error(client, device, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ok = send(client, headers, conversation["id"], "msg-0001").json()
    wait_run(client, headers, ok["run_id"])
    fake.fail_with = (500, "CUDA out of memory")
    bad = send(client, headers, conversation["id"], "msg-0002").json()
    wait_run(client, headers, bad["run_id"])
    messages = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()["messages"]
    by_id = {m["id"]: m for m in messages}
    for ids in (ok, bad):
        assert by_id[ids["user_message_id"]]["run_id"] == ids["run_id"]
        assert by_id[ids["assistant_message_id"]]["run_id"] == ids["run_id"]
        assert by_id[ids["user_message_id"]]["error"] is None
    assert by_id[ok["assistant_message_id"]]["error"] is None
    assert by_id[bad["assistant_message_id"]]["error"]["code"] == "model_error"
    assert set(by_id[bad["assistant_message_id"]]["error"]) == {"code", "message"}


def test_cancelled_run_error_is_visible_on_the_message(client, device, fake):
    fake.delay = 1.0
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    time.sleep(0.1)
    client.post(f"/api/v1/runs/{ids['run_id']}/cancel", headers=headers)
    wait_run(client, headers, ids["run_id"])
    messages = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()["messages"]
    assert messages[1]["error"]["code"] == "cancelled"


def test_message_page_fetches_runs_in_one_query(client, device, ctx):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    for n in range(3):
        wait_run(client, headers, send(client, headers, conversation["id"], f"msg-000{n}").json()["run_id"])
    calls = []
    original = ctx.store.runs_for_messages
    ctx.store.runs_for_messages = lambda ids: calls.append(list(ids)) or original(ids)
    client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers)
    assert len(calls) == 1 and len(calls[0]) == 6


def test_cold_load_publishes_model_state_loading_then_ready(client, device, ctx, fake):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"], model="qwen3.8-27b").json()
    wait_run(client, headers, ids["run_id"])
    events = events_of(ctx, "model.state", "run.done")
    assert [(e["type"], e["data"].get("state")) for e in events] == [
        ("model.state", "loading"), ("model.state", "ready"), ("run.done", None)]
    assert events[0]["data"] == {"name": "qwen3.8-27b", "state": "loading"}
    assert events[1]["data"] == {"name": "qwen3.8-27b", "state": "ready"}


def test_warm_model_publishes_no_model_state(client, device, ctx):
    run_for(client, device["headers"])
    assert events_of(ctx, "model.state") == []


def test_failed_cold_load_publishes_model_state_failed(client, device, ctx, fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    fake.fail_with = (502, "Model başlatılamadı")
    fake.loading_items = [failed_job(time.time())]
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    states = [e["data"] for e in events_of(ctx, "model.state")]
    assert [s["state"] for s in states] == ["loading", "failed"]
    assert states[1] == {"name": "qwen3.8-27b", "state": "failed", "message": run["error"]["message"]}


def test_failing_web_search_does_not_fail_the_run(client, device, ctx, fake):
    ctx.runs._search = FailingSearch()
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"], web=True).json()
    run = wait_run(client, headers, ids["run_id"])
    assert run["state"] == "done" and run["sources"] == []
    details = [e["data"] for e in events_of(ctx, "run.status") if e["data"]["stage"] == "searching"]
    assert details[0]["detail"] == "Web araması yapılamadı, cevap web olmadan üretiliyor."
    assert details[0]["assistant_message_id"] == ids["assistant_message_id"]


def test_photo_switch_status_is_published_at_submit_time(client, device, fake, ctx):
    image = io.BytesIO()
    Image.new("RGB", (20, 20), "blue").save(image, "JPEG")
    path = ctx.settings.uploads_dir / "U2.jpg"
    path.write_bytes(image.getvalue())
    ctx.store.add_upload(upload_id="U2", device_id=ctx.store.list_devices()[0]["id"], kind="image",
                         mime="image/jpeg", path=str(path), size=path.stat().st_size, text=None,
                         meta={"name": "a.jpg"})
    fake.delay = 1.0
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"], "msg-0001").json()
    time.sleep(0.2)
    second = send(client, headers, conversation["id"], "msg-0002", attachments=["U2"]).json()
    time.sleep(0.2)  # the first run still holds the conversation lock
    mine = [e["data"] for e in events_of(ctx, "run.status") if e["data"]["run_id"] == second["run_id"]]
    assert [(d["stage"], d["detail"]) for d in mine] == [("queued", "Fotoğraf için qwen3.8-27b kullanılacak.")]
    client.post(f"/api/v1/runs/{first['run_id']}/cancel", headers=headers)
    client.post(f"/api/v1/runs/{second['run_id']}/cancel", headers=headers)
    wait_run(client, headers, second["run_id"])


# Contract review: offsets, durable deltas, fingerprint, ready/failed, finish_reason

TURKISH = ["Şu ", "🙂", " çok güzel", " 🙂🙂"]


def deltas_of(ctx, run_id):
    return [e["data"] for e in events_of(ctx, "run.delta") if e["data"]["run_id"] == run_id]


def test_delta_offsets_are_contiguous_in_code_points(client, device, ctx, fake):
    fake.reply = TURKISH
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    run = wait_run(client, headers, ids["run_id"])
    deltas = deltas_of(ctx, ids["run_id"])
    assert deltas
    expected = 0
    for delta in deltas:
        assert set(delta) == {"run_id", "assistant_message_id", "offset", "text"}
        assert delta["offset"] == expected
        expected += len(delta["text"])
    text = "".join(TURKISH)
    assert "".join(d["text"] for d in deltas) == text
    assert run["text_so_far"] == text and run["text_length"] == len(text) != len(text.encode())
    detail = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()
    assistant = detail["messages"][-1]
    assert assistant["text_length"] == len(assistant["text"]) == len(text)


def test_offsets_continue_across_several_flushes(client, device, ctx, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.runs.FLUSH_SECONDS", 0.0)

    async def pieces(payload, info, on_open=None):
        info.update(usage=None, finish_reason="stop", reasoning=False)
        for piece in TURKISH:
            yield piece

    ctx.runs._upstream.chat_stream = pieces
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    wait_run(client, headers, ids["run_id"])
    deltas = deltas_of(ctx, ids["run_id"])
    assert [d["text"] for d in deltas] == TURKISH
    assert [d["offset"] for d in deltas] == [0, 3, 4, 14]


def test_persisted_text_equals_published_deltas_at_every_flush(client, device, ctx, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.runs.FLUSH_SECONDS", 0.0)
    samples = []
    original = ctx.bus.deliver

    def sampling_deliver(event):
        if event["type"] == "run.delta":
            data = event["data"]
            stored = ctx.store.get_message(data["assistant_message_id"])["text"]
            logged = "".join(e["data"]["text"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES)
                             if e["type"] == "run.delta" and e["data"]["run_id"] == data["run_id"])
            samples.append((stored, logged))
        return original(event)

    ctx.bus.deliver = sampling_deliver

    async def pieces(payload, info, on_open=None):
        info.update(usage=None, finish_reason="stop", reasoning=False)
        for piece in TURKISH:
            yield piece

    ctx.runs._upstream.chat_stream = pieces
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    wait_run(client, headers, ids["run_id"])
    assert len(samples) == len(TURKISH)
    assert all(stored == logged for stored, logged in samples)
    assert samples[-1][0] == "".join(TURKISH)


def test_delta_text_and_event_are_written_in_one_transaction(client, device, ctx, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.runs.FLUSH_SECONDS", 0.0)
    real = ctx.store.append_event

    def failing(type_, data):
        if type_ == "run.delta":
            raise RuntimeError("disk full")
        return real(type_, data)

    ctx.store.append_event = failing

    async def pieces(payload, info, on_open=None):
        yield "ab"
        yield "cd"

    ctx.runs._upstream.chat_stream = pieces
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    run = wait_run(client, headers, ids["run_id"])
    assert run["state"] == "error"
    assert ctx.store.get_message(ids["assistant_message_id"])["text"] == ""  # the text write rolled back too


def test_no_two_second_checkpoint_remains():
    import sisyphos_gateway.runs as runs_module
    assert not hasattr(runs_module, "CHECKPOINT_SECONDS")


def test_idempotency_covers_attachments_web_and_model(client, device, ctx, fake):
    headers = device["headers"]
    owner = ctx.store.list_devices()[0]
    for upload_id in ("UP1", "UP2"):
        path = ctx.settings.uploads_dir / f"{upload_id}.txt"
        path.write_text("x")
        ctx.store.add_upload(upload_id=upload_id, device_id=owner["id"], kind="text", mime="text/plain",
                             path=str(path), size=1, text="metin", meta={"name": "a.txt"})
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"], attachments=["UP1"], web=False, model="muse-fast").json()
    wait_run(client, headers, first["run_id"])
    assert send(client, headers, conversation["id"], attachments=["UP1"], web=False,
                model="muse-fast").json() == first
    for change in ({"attachments": ["UP2"]}, {"attachments": []}, {"attachments": ["UP1", "UP2"]},
                   {"web": True}, {"model": "qwen3.8-27b"}, {"model": None}):
        body = {"attachments": ["UP1"], "web": False, "model": "muse-fast", **change}
        response = send(client, headers, conversation["id"], **body)
        assert response.status_code == 409, change
        assert response.json()["error"]["code"] == "idempotency_conflict"
    assert len(fake.requests) == 1


def test_attachment_order_is_part_of_the_fingerprint(client, device, ctx):
    headers = device["headers"]
    owner = ctx.store.list_devices()[0]
    for upload_id in ("UP1", "UP2"):
        path = ctx.settings.uploads_dir / f"{upload_id}.txt"
        path.write_text("x")
        ctx.store.add_upload(upload_id=upload_id, device_id=owner["id"], kind="text", mime="text/plain",
                             path=str(path), size=1, text="metin", meta={"name": "a.txt"})
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"], attachments=["UP1", "UP2"]).json()
    wait_run(client, headers, first["run_id"])
    assert send(client, headers, conversation["id"], attachments=["UP2", "UP1"]).status_code == 409


def test_run_model_ready_is_published_before_any_content(client, device, ctx, fake):
    fake.reasoning = ["Düşünüyorum"]
    fake.reply = []
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["error"]["code"] == "empty_completion"
    states = [e["data"]["state"] for e in events_of(ctx, "model.state")]
    assert states == ["loading", "ready"]


def test_ready_is_published_when_the_stream_opens_not_at_first_content(client, device, ctx, fake):
    fake.states["qwen3.8-27b"] = "unloaded"
    order = []
    original = ctx.bus.publish

    def spy(type_, data):
        order.append((type_, data.get("state") or data.get("stage")))
        return original(type_, data)

    ctx.bus.publish = spy

    async def slow(payload, info, on_open=None):
        info.update(usage=None, finish_reason="stop", reasoning=True)
        if on_open:
            on_open()
        order.append(("upstream", "reasoning"))
        await asyncio.sleep(0.2)
        yield "Merhaba"

    ctx.runs._upstream.chat_stream = slow
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["state"] == "done"
    assert order.index(("model.state", "ready")) < order.index(("upstream", "reasoning"))


def test_context_too_large_during_a_cold_load_publishes_no_failed(client, device, ctx, fake):
    owner = ctx.store.list_devices()[0]
    path = ctx.settings.uploads_dir / "BIG.txt"
    path.write_text("x")
    ctx.store.add_upload(upload_id="BIG", device_id=owner["id"], kind="text", mime="text/plain", path=str(path),
                         size=1, text="kelime " * 20_000, meta={"name": "big.txt"})
    headers = device["headers"]
    conversation = new_conversation(client, headers, model="qwen3.8-27b")
    run = wait_run(client, headers, send(client, headers, conversation["id"], attachments=["BIG"]).json()["run_id"])
    assert run["error"]["code"] == "context_too_large"
    assert "failed" not in [e["data"]["state"] for e in events_of(ctx, "model.state")]


def test_plain_model_error_during_a_cold_load_publishes_no_failed(client, device, ctx, fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    fake.fail_with = (502, "llama-swap servisine erişilemiyor.")
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["error"]["code"] == "model_error"
    # the fake panel still reports the model as unloaded, so the phone's last state is corrected to that
    assert [e["data"]["state"] for e in events_of(ctx, "model.state")] == ["loading", "unloaded"]


def test_run_that_ended_before_ready_publishes_the_real_state_after_the_error(client, device, ctx, fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    fake.fail_with = (502, "llama-swap servisine erişilemiyor.")
    run_for(client, device["headers"], model="qwen3.8-27b")
    types = [e["type"] for e in events_of(ctx, "model.state", "run.error")]
    assert types == ["model.state", "run.error", "model.state"]


def test_ready_run_publishes_no_extra_state_when_it_fails_later(client, device, ctx, fake):
    fake.reasoning, fake.reply = ["Düşünüyorum"], []  # empty completion after the stream opened
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["error"]["code"] == "empty_completion"
    assert [e["data"]["state"] for e in events_of(ctx, "model.state")] == ["loading", "ready"]


def test_sources_carry_read_status(client, device, ctx):
    from sisyphos_gateway.prompt import Source

    class Search:
        async def gather(self, text, history, model, on_stage):
            return [Source(1, "A", "https://a.example/x", "t"),
                    Source(2, "B", "https://b.example/y", "s", read_status="snippet")]

    ctx.runs._search = Search()
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"], web=True).json()
    run = wait_run(client, headers, ids["run_id"])
    assert [s["read_status"] for s in run["sources"]] == ["full", "snippet"]
    event = events_of(ctx, "run.sources")[0]
    assert [s["read_status"] for s in event["data"]["sources"]] == ["full", "snippet"]
    stored = ctx.store.get_message(ids["assistant_message_id"])
    assert [s["read_status"] for s in stored["sources"]] == ["full", "snippet"]


def test_replay_of_a_pre_migration_message_compares_text_and_conversation(client, device, ctx):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    first = send(client, headers, conversation["id"], text="merhaba").json()
    ctx.store._exec("UPDATE messages SET request_hash = NULL")
    assert send(client, headers, conversation["id"], text="merhaba").json() == first
    assert send(client, headers, conversation["id"], text="başka").status_code == 409


def test_finish_reason_reaches_run_done_and_the_run_view(client, device, ctx, fake):
    fake.finish_reason = "length"
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = send(client, headers, conversation["id"]).json()
    run = wait_run(client, headers, ids["run_id"])
    assert run["finish_reason"] == "length"
    (done,) = events_of(ctx, "run.done")
    assert done["data"] == {"run_id": ids["run_id"], "assistant_message_id": ids["assistant_message_id"],
                            "usage": {"prompt_tokens": 10, "completion_tokens": 3}, "finish_reason": "length"}


def test_unfinished_runs_have_a_null_finish_reason(client, device, fake):
    fake.fail_with = (500, "boom")
    run = run_for(client, device["headers"])
    assert run["finish_reason"] is None


def test_a_garbage_stream_line_interrupts_the_run(client, device, fake):
    fake.garbage_after = 1
    run = run_for(client, device["headers"])
    assert run["state"] == "error" and run["error"]["code"] == "stream_interrupted"
    assert run["text_so_far"] == "Mer"


@pytest.mark.parametrize("text", ["", "   "])
def test_empty_text_is_one_error_code(client, device, text):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    response = send(client, headers, conversation["id"], text=text)
    assert response.status_code == 422 and response.json()["error"]["code"] == "empty_message"


def test_patch_racing_delete_is_not_found_and_silent(client, device, ctx):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    original = ctx.catalog.exists

    async def exists_then_delete(name):
        ctx.store.delete_conversation(conversation["id"])
        return await original(name)

    ctx.catalog.exists = exists_then_delete
    before = len(events_of(ctx, "conversation.updated"))
    response = client.patch(f"/api/v1/conversations/{conversation['id']}", json={"model": "muse-fast"},
                            headers=headers)
    assert response.status_code == 404 and response.json()["error"]["code"] == "conversation_not_found"
    assert len(events_of(ctx, "conversation.updated")) == before


def test_run_that_owned_a_load_follows_a_still_loading_model_until_ready(client, device, ctx, fake, monkeypatch):
    from sisyphos_gateway.models import ModelCatalog
    real_state_of, real_settle = ModelCatalog.state_of, ModelCatalog.settle

    async def state_of(self, name):
        return "loading"  # the panel is still loading when the run ends

    async def quick(self, bus, name, **kw):
        return await real_settle(self, bus, name, timeout_s=5, interval_s=0.01)

    monkeypatch.setattr(ModelCatalog, "state_of", state_of)
    monkeypatch.setattr(ModelCatalog, "settle", quick)
    owner = ctx.store.list_devices()[0]
    path = ctx.settings.uploads_dir / "BIG2.txt"
    path.write_text("x")
    ctx.store.add_upload(upload_id="BIG2", device_id=owner["id"], kind="text", mime="text/plain", path=str(path),
                         size=1, text="kelime " * 20_000, meta={"name": "big.txt"})
    headers = device["headers"]
    conversation = new_conversation(client, headers, model="qwen3.8-27b")
    run = wait_run(client, headers, send(client, headers, conversation["id"], attachments=["BIG2"]).json()["run_id"])
    assert run["error"]["code"] == "context_too_large"
    assert [e["data"]["state"] for e in events_of(ctx, "model.state")] == ["loading", "loading"]
    fake.states["qwen3.8-27b"] = "ready"
    monkeypatch.setattr(ModelCatalog, "state_of", real_state_of)
    wait_for_states(ctx, ["loading", "loading", "ready"])


def wait_for_states(ctx, expected, timeout=3.0):
    deadline = time.monotonic() + timeout
    while [e["data"]["state"] for e in events_of(ctx, "model.state")] != expected:
        assert time.monotonic() < deadline, "states not reached"
        time.sleep(0.01)


def test_shutdown_cancels_a_pending_settle(settings, fake, monkeypatch):
    from sisyphos_gateway.models import ModelCatalog
    started = []

    async def forever(self, bus, name, **kw):
        started.append(name)
        await asyncio.sleep(60)

    monkeypatch.setattr(ModelCatalog, "settle", forever)
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as test_client:
        runs = app.state.ctx.runs

        async def go():
            monkeypatch.setattr(ModelCatalog, "state_of", lambda self, name: _loading())
            runs._start_true_state("qwen3.8-27b")
            await asyncio.sleep(0.1)
            assert runs._settling

        test_client.portal.call(go)
        assert started
        pending = list(runs._settling)
    assert all(t.done() for t in pending)


async def _loading():
    return "loading"


@pytest.mark.parametrize("context,first_kept", [("65536", True), ("16384", False)])
def test_a_long_conversation_fills_the_context_of_its_model(client, device, ctx, fake, context, first_kept):
    """60 questions, about 42,000 tokens: all of them fit muse-fast, and a small model is not sent too much."""
    fake.models[0]["fields"] = {"max-model-len": context}
    created = new_conversation(client, device["headers"])
    for number in range(60):
        ctx.store.add_message(created["id"], "user", f"Soru {number}: " + "kısa bir soru metni " * 8)
        ctx.store.add_message(created["id"], "assistant", f"Cevap {number}: " + "yaklaşık iki yüz kelimelik bir cevap metni " * 45)
    run = wait_run(client, device["headers"], send(client, device["headers"], created["id"]).json()["run_id"])
    sent = fake.requests[-1]["messages"]
    assert run["state"] == "done"
    assert any(str(m["content"]).startswith("Soru 0:") for m in sent) is first_kept
    assert sum(len(m["content"]) for m in sent) / 3 < int(context) * 0.75
