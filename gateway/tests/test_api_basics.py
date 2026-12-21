from sisyphos_gateway.api import purge_stale_uploads
from tests.helpers import new_conversation


def test_hello_requires_a_paired_device(client):
    response = client.get("/api/v1/hello")
    assert response.status_code == 401
    assert response.json()["error"]["code"] == "unauthorized"


def test_hello(client, device):
    body = client.get("/api/v1/hello", headers=device["headers"]).json()
    assert (body["device"], body["protocol"]) == ("test-phone", 1)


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
