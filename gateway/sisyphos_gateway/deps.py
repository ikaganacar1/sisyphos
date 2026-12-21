import time

from fastapi import Request

from .state import AppState

LAST_SEEN_INTERVAL = 60.0
clock = time.monotonic  # replaced in tests


async def app_state(request: Request) -> AppState:
    return request.app.state.ctx


async def current_device(request: Request) -> dict:
    state = request.app.state.ctx
    device = state.auth.authenticate(request.headers)
    seen = request.app.state.__dict__.setdefault("last_seen", {})
    now = clock()
    last = seen.get(device["id"])
    if last is None or now - last >= LAST_SEEN_INTERVAL:
        state.store.touch_device(device["id"])
        seen[device["id"]] = now
    return device
