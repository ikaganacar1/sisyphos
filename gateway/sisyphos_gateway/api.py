"""Application factory (spec §3)."""

import asyncio
import contextlib
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from .auth import DeviceAuth
from .config import Settings
from .errors import ApiError
from .events import EventBus
from .models import ModelCatalog, load_capabilities
from .monitor import Monitor
from .routes import conversations, hello, runs as run_routes
from .runs import RunManager
from .search import NullSearch
from .state import AppState
from .store import Store, iso
from .upstream import Upstream

HOUSEKEEPING_SECONDS = 3600
UPLOAD_GRACE = timedelta(hours=24)
HTTP_ERRORS = {404: ("not_found", "Bulunamadı."), 405: ("method_not_allowed", "Bu işlem desteklenmiyor.")}


def purge_stale_uploads(store: Store) -> int:
    """Delete uploads of deleted conversations and never-sent uploads (spec §5.1 DELETE)."""
    stale = store.stale_uploads(iso(datetime.now(timezone.utc) - UPLOAD_GRACE))
    for upload in stale:
        Path(upload["path"]).unlink(missing_ok=True)
        store.delete_upload(upload["id"])
    return len(stale)


async def housekeeping(store: Store, bus: EventBus) -> None:
    while True:
        bus.prune()
        purge_stale_uploads(store)
        await asyncio.sleep(HOUSEKEEPING_SECONDS)


def create_app(settings: Settings, *, upstream_transport=None, search=None, background: bool = True) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        settings.uploads_dir.mkdir(parents=True, exist_ok=True)
        store = Store(settings.db_path)
        bus = EventBus(store, settings.event_max_rows, settings.event_max_days)
        upstream = Upstream(settings.upstream_url, transport=upstream_transport)
        catalog = ModelCatalog(upstream, load_capabilities(settings.capabilities_file))
        runs = RunManager(store=store, bus=bus, upstream=upstream, catalog=catalog, settings=settings,
                          search=search or NullSearch())
        monitor = Monitor(upstream=upstream, store=store, bus=bus, settings=settings,
                          runs_active=lambda: runs.active_count)
        app.state.ctx = AppState(settings=settings, store=store, bus=bus,
                                 auth=DeviceAuth(store, settings.auth_cache_seconds), upstream=upstream,
                                 catalog=catalog, runs=runs, monitor=monitor)
        runs.recover()
        tasks = [asyncio.create_task(monitor.run()), asyncio.create_task(housekeeping(store, bus))] if background else []
        try:
            yield
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            await runs.shutdown()
            for task in list(app.state.ctx.background):
                task.cancel()
            with contextlib.suppress(Exception):
                await upstream.aclose()
            store.close()

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(ApiError)
    async def api_error(_request, exc: ApiError):
        return JSONResponse(exc.body(), status_code=exc.status)

    @app.exception_handler(RequestValidationError)
    async def invalid_request(_request, _exc):
        return JSONResponse({"error": {"code": "invalid_request", "message": "İstek geçersiz."}}, status_code=422)

    @app.exception_handler(StarletteHTTPException)
    async def http_error(_request, exc: StarletteHTTPException):
        code, message = HTTP_ERRORS.get(exc.status_code, ("http_error", "İstek işlenemedi."))
        return JSONResponse({"error": {"code": code, "message": message}}, status_code=exc.status_code)

    for module in (hello, conversations, run_routes):
        app.include_router(module.router, prefix="/api/v1")
    return app
