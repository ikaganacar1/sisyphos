import time
from contextlib import contextmanager

from sisyphos_gateway.store import ALL_DEVICES
from tests.certs import auth_headers, make_cert

URL = "/api/v1/events"
TOOL_CAPS = ("default_text: muse-fast\ndefault_vision: qwen3.8-27b\nmodels:\n"
             "  muse-fast:\n    tools: true\n    tools_verified: true\n"
             "  qwen3.8-27b:\n    vision: true\n    verified: false\n")
STATUS = {"name": "device.status", "version": 1, "decision": "auto"}
TIME = {"name": "device.time", "version": 1, "decision": "auto"}
ECHO = {"name": "test.echo", "version": 1, "decision": "auto"}


def eventually(check, timeout=5.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = check()
        if value:
            return value
        time.sleep(0.02)
    raise AssertionError("condition not met in time")


def device_id(ctx, device) -> str:
    return ctx.store.device_by_fingerprint(device["cert"]["sha256"])["id"]


def second_device(ctx):
    """A second paired phone: (device id, auth headers)."""
    other = make_cert("other-phone")
    ctx.store.add_device("other-phone", other["sha256"], other["serial"])
    return ctx.store.device_by_fingerprint(other["sha256"])["id"], auth_headers(other)


@contextmanager
def phone(client, ctx, device, tools=(STATUS,)):
    """An open event socket offering `tools`, registered with the gateway before the block runs."""
    with client.websocket_connect(URL, headers=device["headers"]) as ws:
        ws.send_json({"type": "hello", "data": {"last_seq": ctx.store.event_bounds()[1], "app_version": "test",
                                                "tools": list(tools)}})
        eventually(lambda: ctx.device_tools.is_connected(device_id(ctx, device)))
        yield ws


def pending(ctx, run_id, index=0):
    return eventually(lambda: (ctx.store.pending_proposals(run_id) + [None] * (index + 1))[index])


def answer(client, device, run_id, proposal_id, status="ok", result=None):
    body = {"proposal_id": proposal_id, "status": status}
    if result is not None:
        body["result"] = result
    return client.post(f"/api/v1/runs/{run_id}/tool-results", json=body, headers=device["headers"])


def tool_events(ctx, run_id):
    return [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"].startswith("tool.") and e["data"]["run_id"] == run_id]


def proposal_rows(ctx, run_id):
    return ctx.store._all("SELECT * FROM tool_proposals WHERE run_id = ? ORDER BY created_at, id", (run_id,))
