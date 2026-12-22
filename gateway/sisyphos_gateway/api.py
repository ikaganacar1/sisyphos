"""Application factory (spec §3)."""

import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from .auth import DeviceAuth
from .config import Settings
from .device_tools import DeviceTools
from .doctorwatch import DoctorWatch
from .errors import ApiError
from .events import EventBus
from .models import ModelCatalog, load_capabilities
from .monitor import Monitor
from .routes import (conversations, events as event_routes, hello, models as model_routes,
                     monitor as monitor_routes, runs as run_routes, speech as speech_routes,
                     uploads as upload_routes)
from .repair import Repairs
from .runs import RunManager
from .reader import Reader
from .search import NullSearch, WebSearch
from .searxng import SearxngClient
from .state import AppState
from .store import Store, iso
from .upstream import Upstream, UpstreamError

LOG = logging.getLogger(__name__)
UPLOADS_PATH = "/api/v1/uploads"
MULTIPART_OVERHEAD = 64 * 1024
HOUSEKEEPING_SECONDS = 3600
UPLOAD_GRACE = timedelta(hours=24)
DELETED_GRACE = timedelta(hours=24)  # after this, a deleted conversation's text and run events go too
HTTP_ERRORS = {404: ("not_found", "Bulunamadı."), 405: ("method_not_allowed", "Bu işlem desteklenmiyor.")}


def purge_stale_uploads(store: Store) -> int:
    """Delete uploads of deleted conversations and never-sent uploads (spec §5.1 DELETE)."""
    stale = store.stale_uploads(iso(datetime.now(timezone.utc) - UPLOAD_GRACE))
    for upload in stale:
        Path(upload["path"]).unlink(missing_ok=True)
        store.delete_upload(upload["id"])
    return len(stale)


def purge_deleted_conversations(store: Store) -> int:
    """Remove the text of conversations deleted more than DELETED_GRACE ago (spec §5.1 DELETE)."""
    return store.purge_deleted_conversations(iso(datetime.now(timezone.utc) - DELETED_GRACE))


async def housekeeping(store: Store, bus: EventBus, interval: float = HOUSEKEEPING_SECONDS) -> None:
    while True:
        try:
            bus.prune()
            purge_stale_uploads(store)
            purge_deleted_conversations(store)
        except Exception:
            LOG.exception("housekeeping iteration failed")
        await asyncio.sleep(interval)


class UploadSizeLimit:
    """Pure-ASGI guard for POST /uploads: refuses oversized bodies before Starlette spools them to disk."""

    def __init__(self, app, max_bytes: int):
        self.app = app
        self.limit = max_bytes + MULTIPART_OVERHEAD
        self.max_mib = max_bytes // (1024 * 1024)

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope["method"] != "POST" or scope["path"] != UPLOADS_PATH:
            return await self.app(scope, receive, send)
        headers = {key.decode("latin-1").lower(): value.decode("latin-1") for key, value in scope["headers"]}
        if headers.get("x-client-verify") != "SUCCESS" or not headers.get("x-client-cert"):
            denied = JSONResponse(ApiError(401, "unauthorized", "İstemci sertifikası doğrulanmadı.").body(),
                                  status_code=401)
            return await denied(scope, receive, send)
        refusal = JSONResponse({"error": {"code": "too_large",
                                          "message": f"Dosya {self.max_mib} MiB sınırını aşıyor."}}, status_code=413)
        declared = dict(scope["headers"]).get(b"content-length", b"")
        if declared.isdigit() and int(declared) > self.limit:
            return await refusal(scope, receive, send)
        total = 0
        rejected = False

        async def counted_receive():
            nonlocal total, rejected
            if rejected:
                return {"type": "http.disconnect"}
            message = await receive()
            if message["type"] == "http.request":
                total += len(message.get("body", b""))
                if total > self.limit:
                    rejected = True
                    await refusal(scope, receive, send)
                    return {"type": "http.disconnect"}
            return message

        async def guarded_send(message):
            if not rejected:
                await send(message)

        try:
            await self.app(scope, counted_receive, guarded_send)
        except Exception:
            if not rejected:
                raise


def create_app(settings: Settings, *, upstream_transport=None, search=None, background: bool = True) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        settings.uploads_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        settings.uploads_dir.chmod(0o700)
        store = Store(settings.db_path)
        upstream = runs = searxng = reader = None
        tasks: list[asyncio.Task] = []
        try:
            bus = EventBus(store, settings.event_max_rows, settings.event_max_days)
            upstream = Upstream(settings.upstream_url, transport=upstream_transport)
            catalog = ModelCatalog(upstream, load_capabilities(settings.capabilities_file))
            provider = search
            if provider is None and settings.searxng_url:
                searxng = SearxngClient(settings.searxng_url)
                reader = Reader()
                provider = WebSearch(searxng, reader, upstream, catalog.capabilities, model_ready=catalog.is_ready)
            device_tools = DeviceTools()
            runs = RunManager(store=store, bus=bus, upstream=upstream, catalog=catalog, settings=settings,
                              search=provider or NullSearch(), device_tools=device_tools)
            monitor = Monitor(upstream=upstream, store=store, bus=bus, settings=settings,
                              runs_active=lambda: runs.active_count)
            app.state.ctx = AppState(settings=settings, store=store, bus=bus,
                                     auth=DeviceAuth(store, settings.auth_cache_seconds), upstream=upstream,
                                     catalog=catalog, runs=runs, monitor=monitor,
                                     device_tools=device_tools, repairs=Repairs())
            runs.recover()
            if background:
                watch = DoctorWatch(store=store, bus=bus, settings=settings)
                tasks = [asyncio.create_task(monitor.run()), asyncio.create_task(housekeeping(store, bus)),
                         asyncio.create_task(watch.run())]
            yield
        finally:
            try:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
            except Exception:
                LOG.exception("background task shutdown failed")
            if runs is not None:
                try:
                    await runs.shutdown()
                except Exception:
                    LOG.exception("run manager shutdown failed")
            try:
                pending = list(getattr(getattr(app.state, "ctx", None), "background", ()))
                for task in pending:
                    task.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
            except Exception:
                LOG.exception("background action shutdown failed")
            for closable in (searxng, reader):
                if closable is not None:
                    try:
                        await closable.aclose()
                    except Exception:
                        LOG.exception("web search close failed")
            if upstream is not None:
                try:
                    await upstream.aclose()
                except Exception:
                    LOG.exception("upstream close failed")
            try:
                store.close()
            except Exception:
                LOG.exception("store close failed")

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(ApiError)
    async def api_error(_request, exc: ApiError):
        return JSONResponse(exc.body(), status_code=exc.status)

    @app.exception_handler(UpstreamError)
    async def upstream_error(_request, exc: UpstreamError):
        status = 503 if exc.code == "upstream_busy" else 502
        return JSONResponse({"error": {"code": exc.code, "message": exc.message}}, status_code=status)

    @app.exception_handler(RequestValidationError)
    async def invalid_request(_request, _exc):
        return JSONResponse({"error": {"code": "invalid_request", "message": "İstek geçersiz."}}, status_code=422)

    @app.exception_handler(StarletteHTTPException)
    async def http_error(_request, exc: StarletteHTTPException):
        code, message = HTTP_ERRORS.get(exc.status_code, ("http_error", "İstek işlenemedi."))
        return JSONResponse({"error": {"code": code, "message": message}}, status_code=exc.status_code,
                            headers=getattr(exc, "headers", None))

    @app.exception_handler(Exception)
    async def unexpected_error(request, exc: Exception):
        LOG.error("unhandled error on %s %s", request.method, request.url.path, exc_info=exc)
        return JSONResponse({"error": {"code": "internal_error",
                                       "message": "Sunucuda beklenmeyen bir hata oluştu."}}, status_code=500)

    app.add_middleware(UploadSizeLimit, max_bytes=settings.max_upload_bytes)
    for module in (hello, conversations, run_routes, upload_routes, model_routes, monitor_routes, event_routes,
                   speech_routes):
        app.include_router(module.router, prefix="/api/v1")
    return app
