from fastapi import APIRouter, Depends

from ..deps import app_state, current_device
from ..errors import ApiError
from ..store import TERMINAL_RUN_STATES

router = APIRouter()


def existing_run(state, run_id: str) -> dict:
    run = state.store.get_run(run_id)
    if run is None:
        raise ApiError(404, "run_not_found", "Cevap işi bulunamadı.")
    return run


@router.get("/runs/{run_id}")
async def get_run(run_id: str, state=Depends(app_state), _=Depends(current_device)):
    return state.runs.view(existing_run(state, run_id))


@router.post("/runs/{run_id}/cancel")
async def cancel_run(run_id: str, state=Depends(app_state), _=Depends(current_device)):
    run = existing_run(state, run_id)
    if run["state"] in TERMINAL_RUN_STATES or not state.runs.cancel(run_id):
        raise ApiError(409, "run_finished", "Bu cevap zaten tamamlandı.")
    return {"ok": True}
