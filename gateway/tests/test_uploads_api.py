import dataclasses
import io

import httpx
from fastapi.testclient import TestClient
from PIL import Image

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
