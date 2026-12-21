import dataclasses
import io
import os
import sqlite3
import stat

import httpx
import pytest
from fastapi.testclient import TestClient
from PIL import Image
from starlette.datastructures import UploadFile

from sisyphos_gateway.api import create_app
from tests.certs import auth_headers, make_cert


def jpeg() -> bytes:
    out = io.BytesIO()
    Image.new("RGB", (40, 30), "green").save(out, "JPEG")
    return out.getvalue()


def test_photo_upload(client, device, ctx):
    response = client.post("/api/v1/uploads", files={"file": ("a.jpg", jpeg(), "image/jpeg")},
                           headers=device["headers"])
    assert response.status_code == 201
    body = response.json()
    assert body["kind"] == "image" and body["chars"] is None
    upload = ctx.store.get_upload(body["upload_id"])
    assert upload["meta"]["name"] == "a.jpg"
    assert (ctx.settings.uploads_dir / f"{body['upload_id']}.jpg").exists()


def test_text_upload_reports_chars(client, device):
    response = client.post("/api/v1/uploads", files={"file": ("n.txt", "merhaba".encode(), "text/plain")},
                           headers=device["headers"])
    assert response.json()["chars"] == 7


def test_unsupported_type(client, device):
    response = client.post("/api/v1/uploads", files={"file": ("x.exe", b"MZ\x90\x00", "application/octet-stream")},
                           headers=device["headers"])
    assert response.status_code == 415


def test_too_large(settings, fake):
    # Its own app with a 10-byte limit. It must not use the `client`/`device` fixtures:
    # those open a second app on the same SQLite file.
    small = dataclasses.replace(settings, max_upload_bytes=10)
    cert = make_cert("small-phone")
    app = create_app(small, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as client:
        app.state.ctx.store.add_device("small-phone", cert["sha256"], cert["serial"])
        response = client.post("/api/v1/uploads", files={"file": ("a.jpg", jpeg(), "image/jpeg")},
                               headers=auth_headers(cert))
    assert response.status_code == 413 and response.json()["error"]["code"] == "too_large"


@pytest.fixture
def small(settings, fake):
    """An app with a 10-byte upload limit (own app: never next to `client`, same SQLite file)."""
    cert = make_cert("small-phone")
    app = create_app(dataclasses.replace(settings, max_upload_bytes=10),
                     upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as test_client:
        app.state.ctx.store.add_device("small-phone", cert["sha256"], cert["serial"])
        yield test_client, auth_headers(cert)


@pytest.fixture
def entered(monkeypatch):
    """Records whether the route handler (or the processing step) was reached."""
    calls = []
    original = UploadFile.read

    async def read(self, size=-1):
        calls.append("read")
        return await original(self, size)

    monkeypatch.setattr(UploadFile, "read", read)
    monkeypatch.setattr("sisyphos_gateway.routes.uploads.process", lambda *a, **k: calls.append("process"))
    return calls


def test_huge_content_length_is_refused_before_parsing(small, entered):
    client, headers = small
    response = client.post("/api/v1/uploads", files={"file": ("a.txt", b"hi", "text/plain")},
                           headers={**headers, "content-length": "999999999"})
    assert response.status_code == 413 and response.json()["error"]["code"] == "too_large"
    assert entered == []


def test_chunked_body_over_the_limit_is_refused(small, entered):
    client, headers = small

    def body():
        for _ in range(4):
            yield b"x" * 40_000  # 160 kB, no Content-Length

    response = client.post("/api/v1/uploads", content=body(),
                           headers={**headers, "content-type": "multipart/form-data; boundary=zz"})
    assert response.status_code == 413 and response.json()["error"]["code"] == "too_large"
    assert entered == []


def test_db_failure_leaves_no_file(client, device, ctx, monkeypatch):
    def boom(**_):
        raise RuntimeError("db")

    monkeypatch.setattr(ctx.store, "add_upload", boom)
    quiet = TestClient(client.app, raise_server_exceptions=False)
    response = quiet.post("/api/v1/uploads", files={"file": ("a.jpg", jpeg(), "image/jpeg")},
                          headers=device["headers"])
    assert response.status_code == 500
    assert os.listdir(ctx.settings.uploads_dir) == []


def test_upload_permissions(client, device, ctx):
    body = client.post("/api/v1/uploads", files={"file": ("a.jpg", jpeg(), "image/jpeg")},
                       headers=device["headers"]).json()
    mode = lambda path: stat.S_IMODE(os.stat(path).st_mode)
    assert mode(ctx.settings.uploads_dir) == 0o700
    assert mode(ctx.settings.uploads_dir / f"{body['upload_id']}.jpg") == 0o600
    assert [n for n in os.listdir(ctx.settings.uploads_dir) if n.endswith(".tmp")] == []


def test_upload_requires_a_paired_device(client):
    response = client.post("/api/v1/uploads", files={"file": ("a.txt", b"hi", "text/plain")})
    assert response.status_code == 401


def test_upload_of_another_device_cannot_be_attached(client, device, ctx):
    upload_id = client.post("/api/v1/uploads", files={"file": ("n.txt", b"hello", "text/plain")},
                            headers=device["headers"]).json()["upload_id"]
    other = make_cert("other-phone")
    ctx.store.add_device("other-phone", other["sha256"], other["serial"])
    headers = auth_headers(other)
    conversation = client.post("/api/v1/conversations", json={}, headers=headers).json()
    response = client.post(f"/api/v1/conversations/{conversation['id']}/messages", headers=headers,
                           json={"client_msg_id": "msg-0001", "text": "Selam", "attachments": [upload_id]})
    assert response.status_code == 404 and response.json()["error"]["code"] == "upload_not_found"


def test_unauthenticated_upload_is_refused_before_the_body_is_processed(client, device, monkeypatch):
    from sisyphos_gateway.routes import uploads as upload_routes
    calls = []
    monkeypatch.setattr(upload_routes, "process", lambda *a, **k: calls.append(a))
    files = {"file": ("n.txt", b"merhaba", "text/plain")}
    for headers in ({}, {"X-Client-Verify": "SUCCESS"}, {"X-Client-Cert": device["cert"]["header"]},
                    {"X-Client-Verify": "FAILED:expired", "X-Client-Cert": device["cert"]["header"]}):
        response = client.post("/api/v1/uploads", files=files, headers=headers)
        assert response.status_code == 401
        assert response.json()["error"]["code"] == "unauthorized"
    assert calls == []


@pytest.mark.anyio
async def test_middleware_answers_401_without_reading_the_body():
    from sisyphos_gateway.api import UploadSizeLimit

    async def app(scope, receive, send):
        raise AssertionError("must not reach the app")

    async def receive():
        raise AssertionError("body must not be read")

    sent = []

    async def send(message):
        sent.append(message)

    scope = {"type": "http", "method": "POST", "path": "/api/v1/uploads", "headers": [(b"content-length", b"10")]}
    await UploadSizeLimit(app, 1024)(scope, receive, send)
    assert sent[0]["status"] == 401
    assert b'"unauthorized"' in sent[1]["body"]
