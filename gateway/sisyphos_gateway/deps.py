from fastapi import Request

from .state import AppState


async def app_state(request: Request) -> AppState:
    return request.app.state.ctx


async def current_device(request: Request) -> dict:
    return request.app.state.ctx.auth.authenticate(request.headers)
