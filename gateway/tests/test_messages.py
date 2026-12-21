import io
import time

import httpx
from fastapi.testclient import TestClient
from PIL import Image

from sisyphos_gateway.api import create_app
from sisyphos_gateway.store import Store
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
    assert run["error"] == {"code": "model_error", "message": "CUDA out of memory"}


def test_failed_cold_start_is_a_load_failure(client, device, fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    fake.fail_with = (502, "Model başlatılamadı")
    fake.loading_items = [failed_job(time.time())]
    run = run_for(client, device["headers"], model="qwen3.8-27b")
    assert run["error"] == {"code": "model_load_failed", "message": "Model başlatılamadı"}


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
        _, run_id = await ctx.runs.submit(conversation=conversation, device=owner, client_msg_id="msg-0001",
                                          text="Selam", model=None, web=False, attachment_ids=[])
        assert ctx.runs.cancel(run_id) is True  # no await since create_task: the task has not run yet
        return run_id

    run_id = client.portal.call(submit_and_cancel)
    assert wait_run(client, device["headers"], run_id)["state"] == "cancelled"
    assert ctx.runs.active_count == 0
    assert [e["type"] for e in ctx.store.events_after(0)].count("run.error") == 1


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
