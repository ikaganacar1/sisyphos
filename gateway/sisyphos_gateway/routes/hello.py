from fastapi import APIRouter, Depends

from .. import __version__
from ..deps import current_device
from ..store import utcnow

router = APIRouter()


@router.get("/hello")
async def hello(device: dict = Depends(current_device)):
    return {"server": "sisyphos-gateway", "version": __version__, "protocol": 1,
            "device": device["name"], "server_time": utcnow()}
