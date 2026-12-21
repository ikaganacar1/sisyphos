from fastapi import APIRouter, Depends

from ..deps import app_state, current_device

router = APIRouter()


@router.get("/monitor/snapshot")
async def snapshot(state=Depends(app_state), _=Depends(current_device)):
    return state.monitor.snapshot
