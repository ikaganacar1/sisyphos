from pathlib import Path

from fastapi import APIRouter, Depends

from .. import __version__
from ..deps import app_state, current_device
from ..store import utcnow

router = APIRouter()


@router.get("/hello")
async def hello(state=Depends(app_state), device: dict = Depends(current_device)):
    return {"server": "sisyphos-gateway", "version": __version__, "protocol": 1,
            "device": device["name"], "server_time": utcnow(),
            "latest_seq": state.store.event_bounds()[1],
            "speech": Path(state.settings.speech_socket).is_socket()}  # without it the app shows no microphone
