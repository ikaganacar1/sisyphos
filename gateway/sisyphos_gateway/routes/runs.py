from typing import Any, Literal

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field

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
async def get_run(run_id: str, state=Depends(app_state), device: dict = Depends(current_device)):
    return state.runs.view(existing_run(state, run_id), device["id"])


class ToolResultIn(BaseModel):
    proposal_id: str = Field(min_length=1, max_length=64)
    status: Literal["ok", "denied", "failed", "unsupported"]
    result: Any = None


@router.post("/runs/{run_id}/tool-results")
async def tool_result(run_id: str, body: ToolResultIn, state=Depends(app_state),
                      device: dict = Depends(current_device)):
    run = existing_run(state, run_id)
    # Another device's run looks like no run at all, so its proposal ids cannot be probed (spec §11.5).
    if run["device_id"] != device["id"] or state.store.get_conversation(run["conversation_id"]) is None:
        raise ApiError(404, "run_not_found", "Cevap işi bulunamadı.")
    proposal = state.store.get_proposal(body.proposal_id)
    if proposal is None or proposal["run_id"] != run_id:
        raise ApiError(404, "proposal_not_found", "Araç önerisi bulunamadı.")
    state.runs.accept_tool_result(proposal, body.status, body.result)
    return {"accepted": True}


@router.post("/runs/{run_id}/cancel")
async def cancel_run(run_id: str, state=Depends(app_state), _=Depends(current_device)):
    run = existing_run(state, run_id)
    if run["state"] in TERMINAL_RUN_STATES or not state.runs.cancel(run_id):
        raise ApiError(409, "run_finished", "Bu cevap zaten tamamlandı.")
    return {"ok": True}
