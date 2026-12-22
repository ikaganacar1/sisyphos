"""In-process panel tests against a fake llama-swap.

Run from the repository root:

    python -m pytest -p no:cacheprovider admin/tests

The interpreter needs the packages in admin/requirements.txt plus pytest.
Nothing here talks to the live services: the panel's upstream is a throwaway
server on a loopback port and its config, state and model root are temporary.
"""

import asyncio
import json
import os
import socket
import sys
import tempfile
import threading
import time
from pathlib import Path

import pytest
import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse

ADMIN = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ADMIN))
sys.dont_write_bytecode = True

CONFIG_TEXT = """\
healthCheckTimeout: 300
globalTTL: 300
models:
  alpha:
    cmd: /usr/bin/llama-server --model /m/alpha.gguf --port ${PORT}
  beta:
    cmd: /usr/bin/llama-server --model /m/beta.gguf --port ${PORT}
selectors:
  alpha-pool:
    targets: [alpha, beta]
    metadata:
      sisyphos_round_robin: 1
"""


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


class Fake:
    """Records what reaches the fake llama-swap and answers from `self.*`."""

    def __init__(self):
        self.reset()

    def reset(self):
        self.requests = []
        self.running = []
        self.inflight = []
        self.events_opened = threading.Event()
        self.reloads = True
        self.reload_delay = 0.0
        self.events_status = 200
        self.activity = []


fake = Fake()
upstream = FastAPI()


@upstream.get("/running")
async def running():
    return {"running": fake.running}


@upstream.get("/api/metrics/activity")
async def activity(request: Request):
    fake.requests.append(("GET", "/api/metrics/activity", dict(request.headers), b""))
    return {"data": fake.activity}


def config_signature():
    info = Path(os.environ["LLAMA_SWAP_CONFIG"]).stat()
    return info.st_ino, info.st_mtime_ns


@upstream.get("/api/events")
async def events():
    if fake.events_status != 200:
        return JSONResponse({"error": "no events"}, fake.events_status)

    async def stream():
        states = [{"id": row["model"], "state": row["state"]} for row in fake.running]
        snapshot = {"operation": "snapshot", **({"requests": fake.inflight} if fake.inflight else {})}
        for kind, data in (("modelStatus", states), ("inflight", snapshot)):
            yield ("event:message\ndata:" + json.dumps({"type": kind, "data": json.dumps(data)}) + "\n\n").encode()
        fake.events_opened.set()
        # Like llama-swap, the stream ends when a configuration reload starts.
        opened = config_signature()
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            await asyncio.sleep(0.02)
            if fake.reloads and config_signature() != opened:
                await asyncio.sleep(fake.reload_delay)
                return
    return StreamingResponse(stream(), media_type="text/event-stream")


@upstream.api_route("/{path:path}", methods=["GET", "POST", "PUT", "HEAD", "OPTIONS"])
async def anything(request: Request, path: str):
    body = await request.body()
    fake.requests.append((request.method, "/" + path, dict(request.headers), body))
    return JSONResponse({"ok": True, "path": path}, headers={"Access-Control-Allow-Origin": "*"})


UPSTREAM_PORT = free_port()
SCRATCH = Path(tempfile.mkdtemp(prefix="panel-tests-"))
os.environ.update({
    "LLAMA_SWAP_URL": f"http://127.0.0.1:{UPSTREAM_PORT}",
    "LLAMA_SWAP_CONFIG": str(SCRATCH / "etc" / "config.yaml"),
    "LLAMA_ADMIN_STATE": str(SCRATCH / "state"),
    "LLAMA_MODEL_ROOT": str(SCRATCH / "models"),
    "LLAMA_ADMIN_PANEL_HOSTS": "panel.test",
})
(SCRATCH / "etc" / "backups").mkdir(parents=True)
(SCRATCH / "models").mkdir()


@pytest.fixture(scope="session", autouse=True)
def fake_llama_swap():
    server = uvicorn.Server(uvicorn.Config(upstream, host="127.0.0.1", port=UPSTREAM_PORT, log_level="error"))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    deadline = time.monotonic() + 10
    while not server.started and time.monotonic() < deadline:
        time.sleep(0.02)
    yield fake
    server.should_exit = True
    thread.join(5)


@pytest.fixture
def panel(monkeypatch):
    import app as panel_app
    import configuration
    from fastapi.testclient import TestClient

    fake.reset()
    panel_app.CONFIG.write_text(CONFIG_TEXT)
    # The deployed validator is the real llama-swap binary. Tests do not need it.
    monkeypatch.setattr(panel_app, "atomic_save",
                        lambda path, old, new: configuration.atomic_save(path, old, new, executable="/bin/true"))
    with TestClient(panel_app.app, base_url="http://panel.test:11435", client=("127.0.0.1", 50000)) as client:
        client.module = panel_app
        client.fake = fake
        yield client
