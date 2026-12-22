from sisyphos_gateway.api import purge_stale_uploads
from tests.helpers import new_conversation


def test_hello_requires_a_paired_device(client):
    response = client.get("/api/v1/hello")
    assert response.status_code == 401
    assert response.json()["error"]["code"] == "unauthorized"


def test_hello(client, device):
    body = client.get("/api/v1/hello", headers=device["headers"]).json()
    assert (body["device"], body["protocol"]) == ("test-phone", 1)
    assert body["latest_seq"] == client.app.state.ctx.store.event_bounds()[1]


def test_hello_latest_seq_follows_the_event_log(client, device, ctx):
    before = client.get("/api/v1/hello", headers=device["headers"]).json()["latest_seq"]
    ctx.bus.publish("model.state", {"name": "x", "state": "ready"})
    assert client.get("/api/v1/hello", headers=device["headers"]).json()["latest_seq"] == before + 1


def test_conversation_crud(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers, model="muse-fast")
    assert conversation["title"] == "Yeni sohbet"
    patched = client.patch(f"/api/v1/conversations/{conversation['id']}", json={"title": "Plan"}, headers=headers)
    assert patched.json()["title"] == "Plan"
    listing = client.get("/api/v1/conversations", headers=headers).json()
    assert [c["id"] for c in listing["items"]] == [conversation["id"]] and listing["next_cursor"] is None
    detail = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()
    assert detail["messages"] == [] and detail["has_more"] is False
    assert client.delete(f"/api/v1/conversations/{conversation['id']}", headers=headers).status_code == 204
    missing = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers)
    assert missing.status_code == 404 and missing.json()["error"]["code"] == "conversation_not_found"


def test_validation_errors_use_the_envelope(client, device):
    response = client.post("/api/v1/conversations", json={"title": ""}, headers=device["headers"])
    assert response.status_code == 422
    assert response.json() == {"error": {"code": "invalid_request", "message": "İstek geçersiz."}}


def test_bad_cursor_and_unknown_before(client, device):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    bad_cursor = client.get("/api/v1/conversations?cursor=no-separator", headers=headers)
    assert bad_cursor.status_code == 400 and bad_cursor.json()["error"]["code"] == "invalid_cursor"
    unknown = client.get(f"/api/v1/conversations/{conversation['id']}?before=NOPE", headers=headers)
    assert unknown.status_code == 404 and unknown.json()["error"]["code"] == "message_not_found"


def test_unknown_route_uses_the_envelope(client, device):
    response = client.get("/api/v1/nope", headers=device["headers"])
    assert response.status_code == 404 and response.json()["error"]["code"] == "not_found"


def test_conversation_with_unknown_model_is_rejected(client, device):
    response = client.post("/api/v1/conversations", json={"model": "does-not-exist"}, headers=device["headers"])
    assert response.status_code == 404 and response.json()["error"]["code"] == "model_not_found"


def test_purge_removes_file_and_row(ctx, tmp_path):
    path = tmp_path / "orphan.txt"
    path.write_text("x")
    ctx.store.add_upload(upload_id="ORPHAN", device_id="d1", kind="text", mime="text/plain", path=str(path),
                         size=1, text="x", meta={})
    ctx.store._exec("UPDATE uploads SET created_at = '2000-01-01T00:00:00.000Z'")
    assert purge_stale_uploads(ctx.store) == 1
    assert not path.exists() and ctx.store.get_upload("ORPHAN") is None


# --- review fixes ---------------------------------------------------------------------------------------------

import asyncio
import sqlite3

import httpx
import pytest
from fastapi import APIRouter
from fastapi.testclient import TestClient

from sisyphos_gateway import api as api_module
from sisyphos_gateway import deps, models
from sisyphos_gateway.api import create_app, housekeeping


def test_unhandled_exception_uses_the_envelope(settings, fake):
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    boom = APIRouter()

    @boom.get("/boom")
    async def raise_error():
        raise RuntimeError("secret detail")

    app.include_router(boom)
    with TestClient(app, raise_server_exceptions=False) as test_client:
        response = test_client.get("/boom")
    assert response.status_code == 500
    assert response.json() == {"error": {"code": "internal_error",
                                         "message": "Sunucuda beklenmeyen bir hata oluştu."}}
    assert "secret detail" not in response.text


def test_startup_failure_closes_the_store(settings, fake, monkeypatch):
    closed = []
    real_close = api_module.Store.close

    def spy(self):
        closed.append(self)
        real_close(self)

    def fail(_path):
        raise RuntimeError("bad capabilities")

    monkeypatch.setattr(api_module.Store, "close", spy)
    monkeypatch.setattr(api_module, "load_capabilities", fail)
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with pytest.raises(RuntimeError, match="bad capabilities"):
        with TestClient(app):
            pass
    assert len(closed) == 1
    with pytest.raises(sqlite3.ProgrammingError):
        closed[0].list_devices()


def test_background_app_shuts_down_cleanly(settings, fake):
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=True)
    with TestClient(app) as test_client:
        store = test_client.app.state.ctx.store
        assert test_client.get("/api/v1/hello").status_code == 401
    with pytest.raises(sqlite3.ProgrammingError):
        store.list_devices()


def test_cleanup_steps_all_run_even_if_one_fails(settings, fake, monkeypatch):
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    seen = {}

    with TestClient(app) as test_client:
        ctx = test_client.app.state.ctx
        seen["store"] = ctx.store

        async def bad_shutdown():
            raise RuntimeError("shutdown failed")

        monkeypatch.setattr(ctx.runs, "shutdown", bad_shutdown)
    with pytest.raises(sqlite3.ProgrammingError):
        seen["store"].list_devices()


def test_housekeeping_survives_a_failing_iteration():
    class FlakyStore:
        calls = 0

        def stale_uploads(self, _before):
            self.calls += 1
            if self.calls == 1:
                raise RuntimeError("disk error")
            return []

    class Bus:
        def prune(self):
            pass

    store = FlakyStore()

    async def run():
        task = asyncio.create_task(housekeeping(store, Bus(), interval=0.01))
        for _ in range(100):
            if store.calls >= 2:
                break
            await asyncio.sleep(0.01)
        alive = not task.done()
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        return alive

    assert asyncio.run(run()) is True
    assert store.calls >= 2


def test_last_seen_is_throttled(client, device, ctx, monkeypatch):
    now = [1000.0]
    monkeypatch.setattr(deps, "clock", lambda: now[0])
    writes = []
    real = ctx.store.touch_device
    monkeypatch.setattr(ctx.store, "touch_device", lambda device_id: (writes.append(device_id), real(device_id)))
    headers = device["headers"]
    client.get("/api/v1/hello", headers=headers)
    now[0] += 30
    client.get("/api/v1/hello", headers=headers)
    assert len(writes) == 1
    now[0] += 31
    client.get("/api/v1/hello", headers=headers)
    assert len(writes) == 2
    assert ctx.store.device_by_fingerprint(device["cert"]["sha256"])["last_seen_at"] is not None


def test_http_exception_keeps_headers(client, device):
    response = client.put("/api/v1/conversations", headers=device["headers"])
    assert response.status_code == 405
    assert "GET" in response.headers["allow"]
    assert response.json()["error"]["code"] == "method_not_allowed"


def test_empty_patch_is_rejected(client, device, ctx):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    seq_before = ctx.store.event_bounds()
    response = client.patch(f"/api/v1/conversations/{conversation['id']}", json={}, headers=headers)
    assert response.status_code == 422
    assert response.json() == {"error": {"code": "empty_patch", "message": "Değiştirilecek bir alan yok."}}
    assert ctx.store.get_conversation(conversation["id"])["updated_at"] == conversation["updated_at"]
    assert ctx.store.event_bounds() == seq_before


CONVERSATION_ROUTES = [
    ("get", "/api/v1/conversations", None),
    ("post", "/api/v1/conversations", {}),
    ("get", "/api/v1/conversations/X", None),
    ("patch", "/api/v1/conversations/X", {"title": "t"}),
    ("delete", "/api/v1/conversations/X", None),
    ("post", "/api/v1/conversations/X/messages", {"client_msg_id": "12345678", "text": "merhaba"}),
]


@pytest.mark.parametrize("method,path,body", CONVERSATION_ROUTES)
def test_conversation_routes_require_client_cert(client, method, path, body):
    response = client.request(method, path, json=body)
    assert response.status_code == 401
    assert response.json()["error"]["code"] == "unauthorized"


def test_revoked_device_gets_403(client, device, ctx):
    ctx.store.revoke_device("test-phone")
    response = client.get("/api/v1/conversations", headers=device["headers"])
    assert response.status_code == 403 and response.json()["error"]["code"] == "device_revoked"


def test_conversation_pagination_visits_each_once(client, device):
    headers = device["headers"]
    created = {new_conversation(client, headers)["id"] for _ in range(31)}
    seen, cursor, pages = [], None, 0
    while True:
        url = "/api/v1/conversations" + (f"?cursor={cursor}" if cursor else "")
        page = client.get(url, headers=headers).json()
        seen += [c["id"] for c in page["items"]]
        pages += 1
        cursor = page["next_cursor"]
        if cursor is None:
            break
    assert pages == 2 and len(seen) == 31 and set(seen) == created


def test_message_pagination(client, device, ctx):
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    ids = [ctx.store.add_message(conversation["id"], "user", f"m{i}")["id"] for i in range(51)]
    first = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()
    assert [m["id"] for m in first["messages"]] == ids[1:] and first["has_more"] is True
    older = client.get(f"/api/v1/conversations/{conversation['id']}?before={ids[1]}", headers=headers).json()
    assert [m["id"] for m in older["messages"]] == ids[:1] and older["has_more"] is False


def test_patch_with_unknown_model_is_rejected(client, device):
    conversation = new_conversation(client, device["headers"])
    response = client.patch(f"/api/v1/conversations/{conversation['id']}", json={"model": "nope"},
                            headers=device["headers"])
    assert response.status_code == 404 and response.json()["error"]["code"] == "model_not_found"


def test_unknown_conversation_is_404(client, device):
    response = client.get("/api/v1/conversations/NOPE", headers=device["headers"])
    assert response.status_code == 404 and response.json()["error"]["code"] == "conversation_not_found"


def test_patch_moves_conversation_to_top(client, device):
    import time
    headers = device["headers"]
    first = new_conversation(client, headers)
    time.sleep(0.01)
    second = new_conversation(client, headers)
    time.sleep(0.01)
    client.patch(f"/api/v1/conversations/{first['id']}", json={"title": "Yeni"}, headers=headers)
    listing = client.get("/api/v1/conversations", headers=headers).json()
    assert [c["id"] for c in listing["items"]] == [first["id"], second["id"]]


def test_panel_outage_on_a_rest_route_is_a_502(client, device, fake):
    fake.fail_paths.add("/api/status")
    response = client.get("/api/v1/models", headers=device["headers"])
    assert response.status_code == 502
    error = response.json()["error"]
    assert error["code"] == "upstream_error" and error["message"]


def test_busy_panel_on_a_rest_route_is_a_503(client, device, ctx, monkeypatch):
    from sisyphos_gateway.upstream import UpstreamError

    async def busy():
        raise UpstreamError("upstream_busy", "Meşgul.")

    monkeypatch.setattr(ctx.catalog, "list", busy)
    response = client.get("/api/v1/models", headers=device["headers"])
    assert response.status_code == 503 and response.json()["error"] == {"code": "upstream_busy", "message": "Meşgul."}


def test_store_is_closed_when_startup_fails(settings, fake, monkeypatch):
    import httpx
    import pytest
    from fastapi.testclient import TestClient

    from sisyphos_gateway import api
    from sisyphos_gateway.store import Store

    closed = []
    original = Store.close
    monkeypatch.setattr(Store, "close", lambda self: (closed.append(True), original(self))[1])

    def boom(**_):
        raise RuntimeError("monitor init")

    monkeypatch.setattr(api, "Monitor", boom)
    app = api.create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with pytest.raises(RuntimeError, match="monitor init"):
        with TestClient(app):
            pass
    assert closed == [True]


def test_housekeeping_purges_deleted_conversations_after_24_hours(client, device, ctx):
    from datetime import datetime, timedelta, timezone
    from sisyphos_gateway.api import purge_deleted_conversations
    from sisyphos_gateway.store import iso
    conversation = ctx.store.create_conversation()
    ctx.store.add_message(conversation["id"], "user", "gizli")
    ctx.store.delete_conversation(conversation["id"])
    assert purge_deleted_conversations(ctx.store) == 0  # deleted just now
    old = iso(datetime.now(timezone.utc) - timedelta(hours=25))
    ctx.store._exec("UPDATE conversations SET deleted_at = ? WHERE id = ?", (old, conversation["id"]))
    assert purge_deleted_conversations(ctx.store) == 1
    assert [m["text"] for m in ctx.store.list_messages(conversation["id"])] == [""]
