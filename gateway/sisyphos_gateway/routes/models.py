import asyncio
import time

from fastapi import APIRouter, Depends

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


async def perform(state, action: str, name: str) -> None:
    state.bus.publish("model.state", {"name": name, "state": PENDING_STATE[action]})
    watcher = None
    try:
        if action == "load":
            watcher = asyncio.create_task(state.catalog.watch_loading(state.bus, name, time.time()))
            async with state.runs.gate.slot(name):
                await state.upstream.model_action(action, name)
        else:
            await state.upstream.model_action(action, name)
    except UpstreamError as exc:
        state.bus.publish("model.state", {"name": name, "state": "failed", "message": exc.message})
        return
    finally:
        if watcher is not None:
            watcher.cancel()
    state.bus.publish("model.state", {"name": name, "state": FINAL_STATE[action]})


@router.post("/models/{name}/{action}", status_code=202)
async def model_action(name: str, action: str, state=Depends(app_state), _=Depends(current_device)):
    if action not in FINAL_STATE:
        raise ApiError(404, "unknown_action", "Bilinmeyen işlem.")
    if not await state.catalog.exists(name):
        raise ApiError(404, "model_not_found", "Model bulunamadı.")
    busy = state.runs.gate.busy_model
    if (action == "load" and busy not in (None, name)) or (action == "unload" and busy == name):
        raise ApiError(409, "model_busy", f"{busy} şu an cevap üretiyor. Bitince tekrar deneyin.")
    task = asyncio.create_task(perform(state, action, name))
    state.background.add(task)
    task.add_done_callback(state.background.discard)
    return {"accepted": True}
