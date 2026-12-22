from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field

from ..deps import app_state, current_device
from ..doctor import client as doctor
from ..errors import ApiError
from ..repair import with_repairs
from ..serverrun import UNAVAILABLE, health

router = APIRouter()


@router.get("/monitor/snapshot")
async def snapshot(state=Depends(app_state), _=Depends(current_device)):
    return state.monitor.snapshot


@router.get("/server/health")
async def server_health(state=Depends(app_state), _=Depends(current_device)):
    """The doctor's report without a model. Measured now, about two seconds; the phone asks for it, nothing polls it."""
    try:
        return with_repairs(health(await doctor.ask_report(state.settings.doctor_socket)))
    except doctor.DoctorUnavailable as exc:
        raise ApiError(503, UNAVAILABLE, str(exc)) from exc


class RepairIn(BaseModel):
    finding: str = Field(min_length=1, max_length=200)


@router.post("/server/repairs")
async def repair(body: RepairIn, state=Depends(app_state), device: dict = Depends(current_device)):
    """The owner said yes on the phone. Runs the remedy of one finding, if the doctor still sees that finding."""
    try:
        result, report = await state.repairs.run(body.finding, device["name"], state.settings.doctor_socket)
    except doctor.DoctorUnavailable as exc:
        raise ApiError(503, UNAVAILABLE, str(exc)) from exc
    return {"result": result, "health": with_repairs(health(report))}
