from fastapi import APIRouter, Depends

from ..deps import app_state, current_device
from ..doctor import client as doctor
from ..errors import ApiError
from ..serverrun import UNAVAILABLE, health

router = APIRouter()


@router.get("/monitor/snapshot")
async def snapshot(state=Depends(app_state), _=Depends(current_device)):
    return state.monitor.snapshot


@router.get("/server/health")
async def server_health(state=Depends(app_state), _=Depends(current_device)):
    """The doctor's report without a model. Measured now, about two seconds; the phone asks for it, nothing polls it."""
    try:
        return health(await doctor.ask_report(state.settings.doctor_socket))
    except doctor.DoctorUnavailable as exc:
        raise ApiError(503, UNAVAILABLE, str(exc)) from exc
