"""Resumable event stream (spec §5.2)."""

import asyncio
import logging
import time
from dataclasses import dataclass

from fastapi import APIRouter, WebSocket
from starlette.websockets import WebSocketDisconnect, WebSocketDisconnected

from ..auth import fingerprint_from_header
from ..device_tools import parse_tools
from ..errors import ApiError
from ..events import wire

router = APIRouter()
LOG = logging.getLogger(__name__)
HELLO_TIMEOUT_SECONDS = 10
SEND_TIMEOUT_SECONDS = 10
CLOSE_CODES = {401: 4401, 403: 4403}


async def read_until_disconnect(websocket: WebSocket) -> None:
    """Consume client frames after hello. Tool results go over REST, so any later client frame is ignored."""
    while True:
        message = await websocket.receive()
        if message["type"] == "websocket.disconnect":
            return


@dataclass(frozen=True)
class Hello:
    last_seq: int
    tools: tuple  # OfferedTool items; empty when absent or malformed (plan P4a T3)


async def read_hello(websocket: WebSocket) -> Hello | None:
    try:
        hello = await asyncio.wait_for(websocket.receive_json(), HELLO_TIMEOUT_SECONDS)
        if hello.get("type") != "hello":
            return None
        data = hello["data"]
        last_seq = data["last_seq"]
        tools = parse_tools(data.get("tools"))
    except (asyncio.TimeoutError, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        return None
    if type(last_seq) is not int or last_seq < 0:  # no bools, floats, strings, Infinity
        return None
    return Hello(last_seq, tools)


@router.websocket("/events")
async def events(websocket: WebSocket):
    state = websocket.app.state.ctx
    await websocket.accept()
    try:
        device = state.auth.authenticate(websocket.headers)
    except ApiError as exc:
        await websocket.close(code=CLOSE_CODES.get(exc.status, 4401), reason=exc.code)
        return
    fingerprint = fingerprint_from_header(websocket.headers.get("x-client-cert"))
    recheck = state.settings.ws_recheck_seconds
    next_check = time.monotonic() + recheck

    def revoked() -> bool:
        """Re-check revocation every `recheck` seconds, also while a long backlog is replayed."""
        nonlocal next_check
        if time.monotonic() < next_check:
            return False
        next_check = time.monotonic() + recheck
        return state.auth.is_revoked(fingerprint)

    async def send(event: dict) -> None:
        await asyncio.wait_for(websocket.send_json(wire(event)), SEND_TIMEOUT_SECONDS)

    # Subscribe before replaying so nothing published in between is lost; seq dedupes the overlap.
    subscription = state.bus.subscribe(device["id"])
    reader = getter = None
    attached = False
    try:
        hello = await read_hello(websocket)
        if hello is None:
            await websocket.close(code=4400, reason="hello_required")
            return
        state.store.touch_device(device["id"])
        state.device_tools.attach(device["id"], hello.tools)
        attached = True

        backlog = state.bus.replay(hello.last_seq, device["id"])
        if backlog is None:
            reset = state.bus.reset_event()
            await send(reset)
            sent = reset["seq"]
        else:
            sent = hello.last_seq
            for event in backlog:
                await send(event)
                sent = event["seq"]
                if revoked():
                    await websocket.close(code=4403, reason="device_revoked")
                    return

        reader = asyncio.create_task(read_until_disconnect(websocket))
        while True:
            getter = getter or asyncio.create_task(subscription.queue.get())
            timeout = max(0.05, next_check - time.monotonic())
            done, _ = await asyncio.wait({getter, reader}, timeout=timeout, return_when=asyncio.FIRST_COMPLETED)
            if reader in done:
                return
            if getter in done:
                event, getter = getter.result(), None
                if event["seq"] > sent:
                    await send(event)
                    sent = event["seq"]
            if subscription.overflowed and subscription.queue.empty():
                await websocket.close(code=4408, reason="overflow")
                return
            if revoked():
                await websocket.close(code=4403, reason="device_revoked")
                return
    except (WebSocketDisconnect, WebSocketDisconnected, OSError, asyncio.TimeoutError):
        pass  # the client went away or stopped reading
    except RuntimeError:
        # Sends after close raise WebSocketDisconnected (handled above); any other RuntimeError is a bug.
        LOG.exception("event stream failed")
    finally:
        for task in (reader, getter):
            if task is not None:
                task.cancel()
        if reader is not None and reader.done() and not reader.cancelled():
            error = reader.exception()
            if error is not None and not isinstance(error, (WebSocketDisconnect, WebSocketDisconnected, OSError)):
                LOG.error("event stream reader failed", exc_info=error)
        if attached:
            state.device_tools.detach(device["id"])
        state.bus.unsubscribe(subscription)
