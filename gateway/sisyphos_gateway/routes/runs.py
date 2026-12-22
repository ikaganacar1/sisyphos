from typing import Any, Literal

import json

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, Field, ValidationError

from ..deps import app_state, current_device
from ..errors import ApiError
from ..store import TERMINAL_RUN_STATES

router = APIRouter()
MAX_RESULT_BODY = 64 * 1024  # raw bytes of a tool-results POST; `result` itself is bounded to 16 KiB later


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


async def read_result_body(request: Request) -> ToolResultIn:
    """The capped, parsed body. Too big is 413; broken or absurdly deep JSON is the usual 422, never a 500."""
    refusal = ApiError(413, "too_large", "İstek gövdesi çok büyük.")
    declared = request.headers.get("content-length", "")
    if declared.isdigit() and int(declared) > MAX_RESULT_BODY:
        raise refusal
    raw = bytearray()
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > MAX_RESULT_BODY:
            raise refusal
    try:
        return ToolResultIn.model_validate(json.loads(bytes(raw)))
    except (ValueError, RecursionError, ValidationError):  # ValueError covers bad JSON and bad UTF-8
        raise ApiError(422, "invalid_request", "İstek geçersiz.") from None


@router.post("/runs/{run_id}/tool-results")
async def tool_result(run_id: str, request: Request, state=Depends(app_state),
                      device: dict = Depends(current_device)):
    body = await read_result_body(request)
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
