import asyncio
import logging
import time

from fastapi import APIRouter, Depends, Request

from ..deps import app_state, current_device
from ..errors import ApiError
from ..upstream import UpstreamError

router = APIRouter()
FINAL_STATE = {"load": "ready", "unload": "unloaded"}
PENDING_STATE = {"load": "loading", "unload": "unloading"}


@router.get("/models")
async def list_models(state=Depends(app_state), _=Depends(current_device)):
    capabilities = state.catalog.capabilities
    return {"items": await state.catalog.list(), "default_text": capabilities.default_text,
            "default_vision": capabilities.default_vision}


LOG = logging.getLogger(__name__)


async def perform(state, action: str, name: str) -> None:
    gate = state.runs.gate
    key = name if action == "load" else f"unload:{name}"  # the sentinel excludes every run, even on `name`
    watcher = None
    started = time.time()
    try:
        if gate.busy_model not in (None, key):
            state.bus.publish("model.state", {"name": name, "state": "queued"})
        async with gate.slot(key):
            state.bus.publish("model.state", {"name": name, "state": PENDING_STATE[action]})
            if action == "load":
                watcher = asyncio.create_task(state.catalog.watch_loading(state.bus, name, time.time()))
            await state.upstream.model_action(action, name)
    except UpstreamError as exc:
        try:
            current = await state.catalog.state_of(name) if action == "load" else None
        except asyncio.CancelledError:
            state.bus.publish("model.state", {"name": name, "state": "failed", "message": "Gateway kapandı."})
            raise
        if current == "ready":  # a slow but successful load: the panel's own timeout is not a failure
            state.bus.publish("model.state", {"name": name, "state": "ready"})
            return
        if current == "loading":  # the panel is still loading: follow it until it settles
            state.bus.publish("model.state", {"name": name, "state": "loading"})
            await state.catalog.settle(state.bus, name, since=started)  # the gate slot is already released
            return
        state.bus.publish("model.state", {"name": name, "state": "failed", "message": exc.message})
        return
    except asyncio.CancelledError:
        state.bus.publish("model.state", {"name": name, "state": "failed", "message": "Gateway kapandı."})
        raise
    except Exception:
        LOG.exception("model %s of %s failed", action, name)
        state.bus.publish("model.state", {"name": name, "state": "failed",
                                          "message": "Beklenmeyen bir hata oluştu."})
        return
    finally:
        if watcher is not None:
            watcher.cancel()
    state.bus.publish("model.state", {"name": name, "state": FINAL_STATE[action]})


@router.post("/models/{name}/{action}", status_code=202)
async def model_action(name: str, action: str, request: Request, state=Depends(app_state),
                       _=Depends(current_device)):
    if action not in FINAL_STATE:
        raise ApiError(404, "unknown_action", "Bilinmeyen işlem.")
    if not await state.catalog.exists(name):
        raise ApiError(404, "model_not_found", "Model bulunamadı.")
    running = getattr(request.app.state, "model_action_task", None)
    if running is not None and not running.done():
        raise ApiError(409, "model_busy", "Başka bir model işlemi sürüyor.")
    busy = state.runs.gate.busy_model
    if action == "load" and busy not in (None, name):
        raise ApiError(409, "model_busy", f"{busy} şu an meşgul. Bitince tekrar deneyin.")
    if action == "unload" and busy == name:
        raise ApiError(409, "model_busy", f"{name} şu an cevap üretiyor. Bitince tekrar deneyin.")
    # A run on `name` may still be admitted before the task starts: perform() holds a sentinel slot for that.
    task = asyncio.create_task(perform(state, action, name))
    request.app.state.model_action_task = task
    state.background.add(task)
    task.add_done_callback(state.background.discard)
    return {"accepted": True}
