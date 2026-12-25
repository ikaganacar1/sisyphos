import asyncio
import fcntl
import json
import logging
import math
import os
import re
import shutil
import subprocess
from contextlib import asynccontextmanager, closing, suppress
from datetime import date, datetime, timedelta, timezone
from ipaddress import ip_address, ip_network
from itertools import cycle
from pathlib import Path
from urllib.parse import quote, urlencode, urlsplit

import httpx
from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse
from pydantic import BaseModel, Field
from ruamel.yaml.error import YAMLError
from starlette.background import BackgroundTask

from configuration import FIELDS, OPTIONS, atomic_save, command_view, mutate_config, parse, revision, routing_view
from downloads import SHARD, Downloads, inspect_repo, search_models
from health import DoctorUnavailable, Reports
from loading import Loading
from history import SCOPES, period
from telemetry import Telemetry, gpu_reading

HERE = Path(__file__).resolve().parent
LOG = logging.getLogger("llama-swap-admin")
CONFIG = Path(os.getenv("LLAMA_SWAP_CONFIG", "/etc/llama-swap/config.yaml"))
STATE_DIR = Path(os.getenv("LLAMA_ADMIN_STATE", "/var/lib/llama-swap-admin"))
MODEL_ROOT = Path(os.getenv("LLAMA_MODEL_ROOT", "/mnt/2tb_ssd/gguf_models"))
UPSTREAM = os.getenv("LLAMA_SWAP_URL", "http://127.0.0.1:11345")
PANEL_HOSTS = {"localhost", "127.0.0.1", "::1"} | {
    host.strip().lower().rstrip(".")
    for host in os.getenv("LLAMA_ADMIN_PANEL_HOSTS", "").split(",") if host.strip()
}


def parse_origins(text):
    return {origin.strip().lower().rstrip("/") for origin in text.split(",") if origin.strip()}


class WithoutPolling(logging.Filter):
    """Successful reads are the open pages asking again every few seconds; they were three quarters of the system journal.
    Actions, refusals and opening the panel stay: without a login those lines are the only record of who used the panel."""

    def filter(self, record):
        args = record.args  # uvicorn: (client address, method, path, HTTP version, status)
        if not isinstance(args, tuple) or len(args) != 5:
            return True
        path = args[2].split("?")[0]
        polling = args[1] == "GET" or path == "/api/health-report"  # the wall screen has the doctor look once a minute
        return not polling or args[4] >= 400 or path == "/"


logging.getLogger("uvicorn.access").addFilter(WithoutPolling())


# Browser origins that may call the inference paths besides the panel's own hosts.
ALLOWED_ORIGINS = parse_origins(os.getenv("LLAMA_ADMIN_ALLOWED_ORIGINS", ""))
PANEL_NETWORKS = (ip_network("100.64.0.0/10"), ip_network("fd7a:115c:a1e0::/48")) + tuple(
    ip_network(network.strip())
    for network in os.getenv("LLAMA_ADMIN_LAN_NETWORKS", "").split(",") if network.strip()
)
INFERENCE_PATHS = {
    "v1/models", "v1/chat/completions", "v1/completions", "v1/responses",
    "v1/embeddings", "v1/messages", "v1/messages/count_tokens", "v1/rerank",
    "v1/reranking", "v1/audio/speech", "v1/audio/transcriptions", "v1/images/generations",
    "v1/images/edits", "models", "props", "health", "completion", "infill", "rerank",
}
TUNING_PATHS = {"v1/chat/completions", "v1/completions", "completion", "infill"}
POOLED_PATHS = TUNING_PATHS | {"v1/responses", "v1/messages"}


class InferencePool:
    def __init__(self, models, parallel):
        self.settings = (models, parallel)
        self.targets = cycle(models)
        self.slots = {model: asyncio.Semaphore(parallel) for model in models}


def read_pools(state):
    _, config = parse(CONFIG.read_text())
    pools = {}
    for alias, selector in (config.get("selectors") or {}).items():
        metadata = selector.get("metadata") or {}
        parallel = metadata.get("sisyphos_round_robin")
        targets = tuple(selector.get("targets") or ())
        if (type(parallel) is not int or parallel < 1 or len(targets) < 2 or
                len(set(targets)) != len(targets) or any(target not in config["models"] for target in targets)):
            continue
        current = state.inference_pools.get(alias)
        pools[alias] = current if current and current.settings == (targets, parallel) else InferencePool(targets, parallel)
    return pools


def inference_pools(state):
    try:
        info = CONFIG.stat()
        signature = (info.st_ino, info.st_mtime_ns, info.st_size)
    except OSError:
        signature = ("unreadable",)
    if signature != state.pool_signature:
        # Remember the file version first, so a broken file is logged once and
        # re-read only after it changes.
        state.pool_signature = signature
        try:
            state.inference_pools = read_pools(state)
        except (OSError, YAMLError, ValueError, AttributeError, TypeError) as exc:
            LOG.warning("Keeping the previous pool settings, %s cannot be used: %s", CONFIG, exc)
    return state.inference_pools


@asynccontextmanager
async def lifespan(app):
    async with httpx.AsyncClient(
        base_url=UPSTREAM, timeout=httpx.Timeout(900, connect=4), trust_env=False
    ) as client, httpx.AsyncClient(
        base_url=UPSTREAM, timeout=httpx.Timeout(900, connect=4, pool=5), trust_env=False
    ) as inference, httpx.AsyncClient(
        base_url=UPSTREAM, timeout=httpx.Timeout(900, connect=4, pool=5), trust_env=False
    ) as events:
        # Long-lived dashboard SSE streams must not consume inference or control slots.
        app.state.inference = inference
        app.state.events = events
        app.state.upstream = client
        app.state.lab_lock = asyncio.Lock()
        app.state.pool_signature = None
        app.state.inference_pools = {}
        STATE_DIR.mkdir(parents=True, exist_ok=True)
        app.state.telemetry = Telemetry(STATE_DIR)
        app.state.downloads = Downloads(app.state.telemetry, MODEL_ROOT / "huggingface", STATE_DIR)
        monitor = asyncio.create_task(app.state.telemetry.run(client))
        app.state.health = Reports()
        app.state.loading = Loading()
        watcher = asyncio.create_task(app.state.loading.run(client))
        try:
            yield
        finally:
            app.state.health.stop()
            monitor.cancel()
            watcher.cancel()
            await asyncio.gather(watcher, return_exceptions=True)
            with suppress(asyncio.CancelledError):
                await monitor
            downloads = app.state.downloads
            if downloads.active_id:
                await downloads.cancel(downloads.active_id)


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


def mutation(request: Request):
    if request.headers.get("X-Llama-Swap-Admin") != "1":
        raise HTTPException(403, "Yönetim isteği doğrulanamadı.")
    origin = request.headers.get("Origin")
    if origin:
        try:
            parsed = urlsplit(origin)
            same_origin = (parsed.scheme, parsed.hostname, parsed.port) == (
                request.url.scheme, request.url.hostname, request.url.port
            )
        except ValueError:
            same_origin = False
        if not same_origin:
            raise HTTPException(403, "İstek panelin kendi adresinden gelmeli.")


HOST_HEADER = re.compile(r"(?:\[([0-9A-Fa-f:.]+)\]|([A-Za-z0-9.-]+))(?::\d{1,5})?")


def host_name(request):
    """The Host header's name, lowercased, or None if the raw header is not a plain host[:port].

    request.url falls back to the server's own address for a header it cannot parse.
    """
    match = HOST_HEADER.fullmatch(request.headers.get("host", ""))
    return (match[1] or match[2]).lower().rstrip(".") if match else None


TOKEN = re.compile(r"[A-Za-z0-9!#$%&'*+.^_`|~-]+")


def origin_allowed(origin):
    if origin.strip().lower().rstrip("/") in ALLOWED_ORIGINS:
        return True
    try:
        parsed = urlsplit(origin)
        host = parsed.hostname
    except ValueError:
        return False
    return parsed.scheme in ("http", "https") and bool(host) and host.rstrip(".") in PANEL_HOSTS


def foreign_browser_request(request):
    """True for a browser request from a page that is not the panel or a listed origin.

    Clients that send neither Origin nor Sec-Fetch-Site (AURA, curl, SDKs) pass.
    """
    origin = request.headers.get("Origin")
    if origin is not None:
        return not origin_allowed(origin)
    return request.headers.get("Sec-Fetch-Site", "").strip().lower() == "cross-site"


@app.middleware("http")
async def security_headers(request, call_next):
    panel_request = request.url.path.lstrip("/") not in INFERENCE_PATHS
    if not panel_request and foreign_browser_request(request):
        return JSONResponse({"error": {"message": "Bu adresten gelen tarayıcı istekleri kabul edilmiyor."}},
                            status_code=403)
    if (not panel_request and request.method == "OPTIONS" and request.headers.get("Origin")
            and "access-control-request-method" in request.headers):
        # llama-swap's own preflight answer lacks Allow-Headers when a config limits its origins.
        asked = [name.strip() for name in request.headers.get("Access-Control-Request-Headers", "").split(",")]
        return Response(status_code=204, headers={
            "Access-Control-Allow-Origin": request.headers["Origin"],
            "Access-Control-Allow-Methods": "GET, POST, HEAD, OPTIONS",
            "Access-Control-Allow-Headers": ", ".join(name for name in asked if TOKEN.fullmatch(name)),
            "Access-Control-Max-Age": "600",
            "Vary": "Origin",
        })
    if panel_request:
        try:
            peer = ip_address(request.client.host if request.client else "")
        except ValueError:
            peer = None
        allowed = peer is not None and (
            peer.is_loopback or any(peer in network for network in PANEL_NETWORKS)
        )
        if not allowed:
            return JSONResponse({"detail": "Panel erişimi yerel ağ ve Tailscale ile sınırlı."}, status_code=403)
        if host_name(request) not in PANEL_HOSTS:
            return JSONResponse({"detail": "Yönetim panelinin adresi tanınmıyor."}, status_code=403)
    response = await call_next(request)
    if not panel_request and (origin := request.headers.get("Origin")):
        # An accepted browser origin gets exactly itself back, never "*".
        response.headers["Access-Control-Allow-Origin"] = origin
        response.headers.append("Vary", "Origin")
    response.headers["X-Content-Type-Options"] = "nosniff"
    if panel_request:
        response.headers["Cache-Control"] = "no-store"
        response.headers["Content-Security-Policy"] = (
            "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
        )
    return response


@app.get("/")
def index():
    return FileResponse(HERE / "index.html")


@app.get("/assets/{asset}")
def assets(asset: str):
    if asset not in {"style.css", "scene.js", "motion.js", "app.js", "hill.js", "lab.js", "history.js", "chat.js", "health.js", "vista.js", "noc.js",
                     "markdown-it.min.js"}:
        raise HTTPException(404)
    return FileResponse(HERE / asset)


def describe(text, tuned=()):
    _, config = parse(text)
    return {
        "revision": revision(text),
        "text": text,
        "ttl": config.get("globalTTL", 0),
        "healthCheckTimeout": config.get("healthCheckTimeout", 120),
        "globalConcurrencyLimit": config.get("globalConcurrencyLimit", 0),
        "fields": {key: {name: aliases[0] for name, aliases in fields.items()}
                   for key, fields in FIELDS.items()},
        "routing": routing_view(config),
        "models": [{"name": name, "embeddings": (entry.get("capabilities") or {}).get("embeddings", False),
                    "tuned": name in tuned, **command_view(entry)}
                   for name, entry in config["models"].items()],
    }


@app.get("/api/config")
def get_config(request: Request):
    try:
        return describe(CONFIG.read_text(), tuned_models(request.app.state.telemetry))
    except (OSError, YAMLError, ValueError, TypeError) as exc:
        raise HTTPException(503, str(exc)) from exc


class Change(BaseModel):
    revision: str
    action: str
    payload: dict


RELOAD_WAIT = 10.0


def apply_change(change, store):
    """Write the change under the config lock. Returns the new view and whether the file changed."""
    try:
        with (CONFIG.parent / ".admin.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            old = CONFIG.read_text()
            if revision(old) != change.revision:
                raise HTTPException(409, "Yapılandırma değişti. Sayfayı yenileyip tekrar deneyin.")
            new = (change.payload["text"] if change.action == "raw" else
                   mutate_config(old, change.action, change.payload))
            # Render before writing: a file the panel cannot show must never be saved.
            view = describe(new)
            if new != old:
                atomic_save(CONFIG, old, new)
                follow_tuning(store, change, {model["name"] for model in view["models"]})
            return describe(new, tuned_models(store)), new != old
    except (YAMLError, ValueError, TypeError, KeyError) as exc:
        raise HTTPException(422, str(exc)) from exc
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise HTTPException(503, str(exc)) from exc


async def watch_reload(client):
    """llama-swap ends its event stream when it starts a reload, so keep one open across the save.

    None when there is no such stream: an error answer ends too, and must not pass for a reload."""
    try:
        async with asyncio.timeout(2):
            response = await client.send(client.build_request("GET", "/api/events"), stream=True)
    except (TimeoutError, httpx.HTTPError):
        return None
    if response.status_code == 200 and response.headers.get("content-type", "").startswith("text/event-stream"):
        return response
    await response.aclose()
    return None


async def reload_visible(client, watch):
    try:
        async with asyncio.timeout(RELOAD_WAIT):
            try:
                async for _ in watch.aiter_raw():
                    pass
            except httpx.HTTPError:
                pass  # The connection was cut by the reload.
            while True:
                try:
                    if (await client.get("/running", timeout=2)).is_success:
                        return True
                except httpx.HTTPError:
                    pass
                await asyncio.sleep(0.2)
    except TimeoutError:
        return False


@app.put("/api/config", dependencies=[Depends(mutation)])
async def save_config(request: Request, change: Change):
    client = request.app.state.events
    watch = await watch_reload(client)
    try:
        view, changed = await asyncio.to_thread(apply_change, change, request.app.state.telemetry)
        if changed:
            request.app.state.loading.expect_stop()
        # None: nothing changed, nothing to wait for. False: saved, but the reload could not be confirmed.
        reloaded = (await reload_visible(client, watch) if watch else False) if changed else None
    finally:
        if watch:
            await watch.aclose()
    return {**view, "reloaded": reloaded}


@app.get("/api/config/impact")
async def reload_impact(request: Request):
    """What a configuration reload would stop: loaded models and running requests."""
    loaded = inflight = 0
    seen = set()
    try:
        async with asyncio.timeout(2):
            async with request.app.state.events.stream("GET", "/api/events", timeout=None) as response:
                response.raise_for_status()
                async for line in response.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    envelope = json.loads(line[5:])
                    data = json.loads(envelope["data"])
                    if envelope["type"] == "modelStatus":
                        loaded = sum(1 for row in data if row.get("state") not in (None, "stopped"))
                    elif envelope["type"] == "inflight":
                        inflight = len(data.get("requests") or [])
                    else:
                        continue
                    seen.add(envelope["type"])
                    if len(seen) == 2:
                        break
    except (TimeoutError, httpx.HTTPError, ValueError, KeyError, TypeError):
        pass
    return {"loaded": loaded, "inflight": inflight, "known": len(seen) == 2}


@app.get("/api/paths")
def discover_models():
    gguf, safetensors = [], []
    for folder, dirs, files in os.walk(MODEL_ROOT):
        dirs[:] = [name for name in dirs if not name.startswith(".") and name != "llama-config"]
        here = Path(folder)
        gguf.extend(str(here / name) for name in files if name.lower().endswith(".gguf"))
        if "config.json" in files and any(name.endswith(".safetensors") for name in files):
            safetensors.append(folder)
    return {"llama-server": sorted(gguf), "vllm": sorted(safetensors)}


@app.get("/api/backend-options")
def backend_options():
    return OPTIONS


def model_weight_size(path, backend, root):
    source = Path(path).resolve()
    if not source.is_relative_to(root):
        return None, False
    expected_size = None
    if backend == "llama-server" and source.suffix.lower() == ".gguf" and source.is_file():
        if match := SHARD.fullmatch(source.name):
            stem, _, count = match.groups()
            if int(count) > 1000:
                return None, False
            files = [source.with_name(f"{stem}-{i:05d}-of-{count}.gguf")
                     for i in range(1, int(count) + 1)]
        else:
            files = [source]
    elif backend == "vllm" and (source / "config.json").is_file():
        index = source / "model.safetensors.index.json"
        if index.is_file():
            if not index.resolve().is_relative_to(root) or index.stat().st_size > 16 * 1024 ** 2:
                return None, False
            manifest = json.loads(index.read_text())
            files = [source / name for name in set(manifest["weight_map"].values())]
            expected_size = manifest.get("metadata", {}).get("total_size")
            if not isinstance(expected_size, int) or expected_size <= 0:
                expected_size = None
        else:
            files = list(source.glob("*.safetensors"))
            if any("-of-" in file.name for file in files):
                return None, True
    else:
        return None, False
    if not files or any(not file.resolve().is_relative_to(root) for file in files):
        return None, False
    if not all(file.is_file() for file in files):
        return expected_size, True
    return sum(file.stat().st_size for file in files), False


@app.get("/api/model-fit")
def model_fit(request: Request, backend: str, path: str = "", model: str = ""):
    if backend not in OPTIONS:
        raise HTTPException(422, "Bilinmeyen model backend’i.")
    store = request.app.state.telemetry
    weight, incomplete = None, False
    if path:
        try:
            weight, incomplete = model_weight_size(path, backend, MODEL_ROOT.resolve())
        except (OSError, RuntimeError, ValueError, AttributeError, KeyError, TypeError):
            pass
    return {
        "peak_mib": store.history(model)["summary"]["memory_peak"] if model else None,
        "weight_bytes": weight, "incomplete": incomplete,
        "gpus": [{key: gpu[key] for key in ("index", "total", "used")}
                 for gpu in store.current["gpus"]],
    }


@app.get("/api/gpus")
def gpus():
    try:
        return gpu_reading()
    except (OSError, subprocess.SubprocessError) as exc:
        raise HTTPException(503, "nvidia-smi çalıştırılamadı.") from exc


async def router_request(request, method, path, payload=None):
    try:
        result = await request.app.state.upstream.request(
            method, path, headers={"Cache-Control": "no-cache"}, json=payload
        )
        result.raise_for_status()
        return result
    except httpx.HTTPStatusError as exc:
        raise HTTPException(exc.response.status_code, exc.response.text[:1200]) from exc
    except httpx.HTTPError as exc:
        raise HTTPException(503, "llama-swap servisine erişilemiyor.") from exc


@app.get("/api/status")
async def model_status(request: Request):
    listing = await router_request(request, "GET", "/v1/models")
    running = await router_request(request, "GET", "/running")
    states = {row["id"]: row.get("status", row.get("state", "stopped"))
              for row in listing.json()["data"]}
    states.update({row["model"]: row.get("state", "running")
                   for row in running.json()["running"]})
    return states


class ModelAction(BaseModel):
    model: str


@app.post("/api/models/{action}", dependencies=[Depends(mutation)])
async def manage_model(request: Request, action: str, target: ModelAction):
    _, config = parse(CONFIG.read_text())
    if target.model not in config["models"]:
        raise HTTPException(404, "Model bulunamadı.")
    model = quote(target.model, safe="")
    if action == "load":
        await router_request(request, "GET", f"/upstream/{model}/health")
    elif action == "unload":
        request.app.state.loading.expect_stop(target.model)
        await router_request(request, "POST", f"/api/models/unload/{model}")
    else:
        raise HTTPException(404)
    return {"ok": True}


@app.post("/api/restart", dependencies=[Depends(mutation)])
def restart(request: Request):
    request.app.state.loading.expect_stop()
    try:
        subprocess.run(["/usr/bin/systemctl", "--no-ask-password", "restart", "llama-swap.service"],
                       check=True, capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.SubprocessError) as exc:
        raise HTTPException(503, "llama-swap yeniden başlatılamadı.") from exc
    return {"ok": True}


@app.get("/api/overview")
def overview(request: Request):
    return request.app.state.telemetry.current


@app.get("/api/gpu-hour")
async def gpu_hour(request: Request):  # async: on the loop that also adds the points
    return request.app.state.telemetry.last_hour()


@app.get("/api/activity")
async def activity(request: Request, model: str = "", page: int = 1):
    parameters = {"page": max(1, page), "limit": 30}
    if model:
        parameters["model"] = model
    answer = await router_request(request, "GET", "/api/metrics/activity?" + urlencode(parameters))
    return answer.json()


# A POST although it changes nothing: measuring is work, and `mutation` keeps other sites from starting it.
@app.post("/api/health-report", dependencies=[Depends(mutation)])
async def health_report(request: Request):
    try:
        return await request.app.state.health.get()
    except DoctorUnavailable as exc:
        raise HTTPException(503, str(exc)) from exc


@app.get("/api/telemetry")
async def telemetry(request: Request, model: str):
    store = request.app.state.telemetry
    saved = await asyncio.to_thread(store.history, model)
    parameters = {"model": model, "limit": 200, "start": (
        datetime.now(timezone.utc) - timedelta(hours=24)
    ).isoformat(timespec="seconds")}
    try:
        answer = await router_request(request, "GET", "/api/metrics/activity?" + urlencode(parameters))
        entries = answer.json().get("data") or []
    except HTTPException:
        entries = []
    success = [row for row in entries if 200 <= row["resp_status_code"] < 300]
    decode = [row["tokens"]["tokens_per_second"] for row in success
              if row["tokens"].get("tokens_per_second", -1) >= 0]
    latency = sorted(row["duration_ms"] for row in success)
    saved["requests"] = {"count": len(entries), "errors": len(entries) - len(success),
                         "decode": sum(decode) / len(decode) if decode else None,
                         "latency": sum(latency) / len(latency) if latency else None,
                         "p95": latency[math.ceil(len(latency) * .95) - 1] if latency else None}
    return saved


@app.get("/api/history")
def daily_history(request: Request, scope: str = "gpu", entity: str | None = None,
                  days: int = 30, start: date | None = None, end: date | None = None):
    if scope not in SCOPES or not 1 <= days <= 366:
        raise HTTPException(422, "Geçersiz veri kaynağı veya gün sayısı.")
    try:
        start, end = period(start, end, days)
    except (ValueError, OverflowError) as exc:
        raise HTTPException(422, str(exc)) from exc
    return request.app.state.telemetry.daily.read(scope, entity or None, start, end)


@app.get("/api/loading")
async def loading(request: Request):
    tracker = request.app.state.loading
    return {"online": tracker.online, "items": [job.view() for job in tracker.jobs.values()]}


@app.get("/api/logs")
async def logs(request: Request, stream: str = "proxy", model: str = ""):
    if stream not in {"proxy", "upstream", "http", "model"}:
        raise HTTPException(422, "Bilinmeyen günlük kaynağı.")
    if stream == "model":
        _, config = parse(CONFIG.read_text())
        if model not in config["models"]:
            raise HTTPException(404, "Model bulunamadı.")
    endpoint = "/logs/stream/" + quote(model if stream == "model" else stream, safe="")
    client = request.app.state.events
    try:
        upstream = await client.send(client.build_request("GET", endpoint), stream=True)
        upstream.raise_for_status()
    except httpx.HTTPError as exc:
        if isinstance(exc, httpx.HTTPStatusError):
            await exc.response.aclose()
        raise HTTPException(503, "Günlük akışı erişilemiyor.") from exc
    return StreamingResponse(upstream.aiter_bytes(), media_type="text/plain",
                             background=BackgroundTask(upstream.aclose))


@app.get("/api/router")
async def router_details(request: Request):
    response = await router_request(request, "GET", "/api/profiles")
    return response.json()


@app.get("/api/inflight")
async def inflight(request: Request):
    client = request.app.state.events

    async def updates():
        try:
            async with client.stream("GET", "/api/events", timeout=None) as response:
                response.raise_for_status()
                async for line in response.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    envelope = json.loads(line[5:])
                    if envelope["type"] != "inflight":
                        continue
                    event = json.loads(envelope["data"])
                    for field in ("request", "requests"):
                        if field in event:
                            rows = [event[field]] if field == "request" else event[field]
                            reduced = [{k: row.get(k) for k in ("id", "model", "timestamp", "elapsed_ms", "req_path")}
                                       for row in rows]
                            event[field] = reduced[0] if field == "request" else reduced
                    yield "data: " + json.dumps(event) + "\n\n"
        except (httpx.HTTPError, ValueError, KeyError):
            return

    return StreamingResponse(updates(), media_type="text/event-stream",
                             headers={"X-Accel-Buffering": "no"})


@app.post("/api/inflight/{request_id}/cancel", dependencies=[Depends(mutation)])
async def cancel_inflight(request: Request, request_id: str):
    if len(request_id) > 160:
        raise HTTPException(422, "İstek kimliği geçersiz.")
    await router_request(request, "POST", "/api/inflight/" + quote(request_id, safe="") + "/cancel")
    return {"ok": True}


class Profile(BaseModel):
    name: str | None


@app.put("/api/router/profile", dependencies=[Depends(mutation)])
async def switch_profile(request: Request, profile: Profile):
    response = await router_request(request, "PUT", "/api/profiles/active", profile.model_dump())
    return response.json()


@app.post("/api/router/{action}", dependencies=[Depends(mutation)])
async def router_control(request: Request, action: str):
    if action not in {"unload", "pause", "resume"}:
        raise HTTPException(404)
    if action == "unload":
        request.app.state.loading.expect_stop()
    await router_request(request, "POST", f"/api/models/{action}")
    return {"ok": True}


TUNING_LIMITS = {
    "temperature": (0, 2), "top_p": (0, 1), "top_k": (-1, 1000000),
    "min_p": (0, 1), "frequency_penalty": (-2, 2), "presence_penalty": (-2, 2),
    "repetition_penalty": (0.01, 10), "repeat_penalty": (0.01, 10),
    "max_tokens": (1, 1000000), "seed": (-1, 9223372036854775807),
}
INTEGER_TUNING = {"top_k", "max_tokens", "seed"}


def tuning_enabled(store):
    with closing(store.connect()) as db:
        return db.execute("SELECT 1 FROM tuning LIMIT 1").fetchone() is not None


def tuned_models(store):
    with closing(store.connect()) as db:
        return {row[0] for row in db.execute("SELECT model FROM tuning")}


def follow_tuning(store, change, models):
    """Live tuning is keyed by model name: move it on a rename, drop it when no such model is left."""
    old, name = change.payload.get("old"), change.payload.get("name")
    with closing(store.connect()) as db, db:
        if change.action in {"model", "model_yaml"} and old and name and name != old:
            db.execute("UPDATE OR REPLACE tuning SET model = ? WHERE model = ?", (name, old))
        gone = [row for row in db.execute("SELECT model FROM tuning").fetchall() if row["model"] not in models]
        db.executemany("DELETE FROM tuning WHERE model = ?", [tuple(row) for row in gone])


def tuning_for(store, name):
    with closing(store.connect()) as db:
        row = db.execute("SELECT payload FROM tuning WHERE model = ?", (name,)).fetchone()
    return json.loads(row[0]) if row else {}


@app.get("/api/tuning")
def read_tuning(request: Request, model: str):
    return tuning_for(request.app.state.telemetry, model)


class Tuning(BaseModel):
    model: str
    values: dict


@app.put("/api/tuning", dependencies=[Depends(mutation)])
def write_tuning(request: Request, payload: Tuning):
    _, config = parse(CONFIG.read_text())
    if payload.model not in config["models"]:
        raise HTTPException(404, "Model bulunamadı.")
    backend = command_view(config["models"][payload.model])["backend"]
    reject = "repeat_penalty" if backend == "vllm" else "repetition_penalty"
    for key, value in payload.values.items():
        limits = TUNING_LIMITS.get(key)
        if (not limits or key == reject or type(value) not in (int, float)
            or not limits[0] <= value <= limits[1]
            or (key in INTEGER_TUNING and not isinstance(value, int))):
            raise HTTPException(422, f"Geçersiz canlı parametre: {key}")
    with closing(request.app.state.telemetry.connect()) as db, db:
        if payload.values:
            db.execute("INSERT OR REPLACE INTO tuning VALUES (?, ?)",
                       (payload.model, json.dumps(payload.values)))
        else:
            db.execute("DELETE FROM tuning WHERE model = ?", (payload.model,))
    return payload.values


@app.get("/api/downloads")
def downloads(request: Request):
    return request.app.state.downloads.list()


@app.get("/api/huggingface/search")
async def hf_search(query: str, backend: str):
    try:
        return await asyncio.to_thread(search_models, query.strip(), backend)
    except ValueError as exc:
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        raise HTTPException(502, "Hugging Face araması tamamlanamadı.") from exc


@app.get("/api/huggingface")
async def hf_catalog(repo: str, revision: str = ""):
    try:
        catalog = await asyncio.to_thread(inspect_repo, repo.strip(), revision.strip())
        catalog["free_bytes"] = shutil.disk_usage(MODEL_ROOT).free
        return catalog
    except ValueError as exc:
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        raise HTTPException(502, "Hugging Face reposuna erişilemedi.") from exc


class Download(BaseModel):
    repo: str
    revision: str = ""
    backend: str
    file: str = ""


@app.post("/api/downloads", dependencies=[Depends(mutation)])
async def hf_download(request: Request, payload: Download):
    catalog = await hf_catalog(payload.repo, payload.revision)
    try:
        return await request.app.state.downloads.start(catalog, payload.backend, payload.file)
    except (ValueError, OSError) as exc:
        raise HTTPException(422, str(exc)) from exc


@app.delete("/api/downloads/{job_id}", dependencies=[Depends(mutation)])
async def hf_cancel(request: Request, job_id: str):
    if not await request.app.state.downloads.cancel(job_id):
        raise HTTPException(404, "Etkin indirme bulunamadı.")
    return {"ok": True}


class LabRequest(BaseModel):
    model: str = Field(min_length=1, max_length=128)
    prompt: str = Field(min_length=1, max_length=12000)
    max_tokens: int = Field(default=256, ge=1, le=1024)
    temperature: float = Field(default=.2, ge=0, le=2)
    use_tuning: bool = True


@app.post("/api/lab", dependencies=[Depends(mutation)])
async def run_lab(request: Request, trial: LabRequest):
    _, config = parse(CONFIG.read_text())
    model = config["models"].get(trial.model)
    if model is None:
        raise HTTPException(404, "Model bulunamadı.")
    if (model.get("capabilities") or {}).get("embeddings"):
        raise HTTPException(422, "Bu model metin üretimi yerine embedding sunuyor.")
    if not trial.prompt.strip():
        raise HTTPException(422, "Bir test istemi yazın.")

    params = {"temperature": trial.temperature}
    if trial.use_tuning:
        values = await asyncio.to_thread(tuning_for, request.app.state.telemetry, trial.model)
        # A diagnostic run always keeps its own explicit output limit.
        params.update((key, value) for key, value in values.items() if key != "max_tokens")
    args = {"model": trial.model, "messages": [{"role": "user", "content": trial.prompt}],
            "max_tokens": trial.max_tokens, "stream": True, "stream_options": {"include_usage": True},
            **params}
    client = request.app.state.inference
    lock = request.app.state.lab_lock
    if lock.locked():
        raise HTTPException(409, "Bir test zaten çalışıyor.")
    def event(payload):
        return ("data: " + json.dumps(payload) + "\n\n").encode()

    async def generate():
        if lock.locked():
            yield event({"error": {"message": "Bir test zaten çalışıyor."}})
            return
        async with lock:
            # Open the browser stream immediately so it can cancel a cold start.
            yield b": test-open\n\n"
            try:
                async with client.stream("POST", "/v1/chat/completions", json=args) as upstream:
                    if not upstream.is_success:
                        detail = (await upstream.aread()).decode(errors="replace")
                        try:
                            reason = json.loads(detail).get("error", {}).get("message") or detail
                        except (ValueError, AttributeError):
                            reason = detail
                        yield event({"error": {"message": str(reason)[:1800]}})
                        return
                    if "text/event-stream" in upstream.headers.get("content-type", ""):
                        async for data in upstream.aiter_bytes():
                            yield data
                    else:
                        yield event(json.loads(await upstream.aread()))
                        yield b"data: [DONE]\n\n"
            except (httpx.HTTPError, ValueError):
                yield event({"error": {"message": "Model akışı tamamlanamadı."}})

    return StreamingResponse(generate(), media_type="text/event-stream",
                             headers={"X-Accel-Buffering": "no"})


async def release_pool_slot(request: Request):
    try:
        yield
    finally:
        slot = getattr(request.state, "pool_slot", None)
        if slot is not None:
            slot.release()
        upstream = getattr(request.state, "inference_response", None)
        if upstream is not None:
            await upstream.aclose()


async def hang_up(request):
    """Returns when the caller is gone. The body has to be read before."""
    while (await request.receive())["type"] != "http.disconnect":
        pass


async def send_unless_gone(client, outgoing, request):
    """The answer once its headers are there, or None when the caller hung up first: closing the request then stops
    the model, which would otherwise finish an answer that nobody reads while the next request waits for its slot."""
    sending, gone = asyncio.create_task(client.send(outgoing, stream=True)), asyncio.create_task(hang_up(request))
    try:
        await asyncio.wait({sending, gone}, return_when=asyncio.FIRST_COMPLETED)
        return sending.result() if sending.done() else None
    finally:
        for task in (sending, gone):
            task.cancel()
        await asyncio.gather(sending, gone, return_exceptions=True)


@app.api_route("/{path:path}", methods=["GET", "POST", "HEAD", "OPTIONS"], include_in_schema=False,
               dependencies=[Depends(release_pool_slot, scope="request")])
async def legacy_api(request: Request, path: str):
    if path not in INFERENCE_PATHS:
        raise HTTPException(404)
    headers = {key: value for key, value in request.headers.items()
               if key in {"authorization", "content-type", "accept", "origin",
                          "access-control-request-method", "access-control-request-headers"}}
    if headers.get("authorization", "").lower().startswith("basic "):
        headers.pop("authorization")
    client = request.app.state.inference
    destination = httpx.URL("/" + path).copy_with(query=request.scope["query_string"])
    body = await request.body()
    if (request.method == "POST" and path in POOLED_PATHS and
            "application/json" in request.headers.get("content-type", "").lower()):
        state = request.app.state
        store = state.telemetry
        pools = inference_pools(state)
        tune = path in TUNING_PATHS and await asyncio.to_thread(tuning_enabled, store)
        if pools or tune:
            try:
                data = json.loads(body)
            except (ValueError, UnicodeError):
                data = None
            if isinstance(data, dict) and isinstance(model := data.get("model"), str):
                pool = pools.get(model)
                if pool is not None:
                    target = next(pool.targets)
                    slot = pool.slots[target]
                    await slot.acquire()
                    request.state.pool_slot = slot
                    if await request.is_disconnected():
                        return Response(status_code=499)
                    data["model"] = model = target
                # Tuning belongs to a model, so a selector request gets the one of the model it picked.
                values = await asyncio.to_thread(tuning_for, store, model) if tune else {}
                if values:
                    data.update(values)
                    if "max_tokens" in values:
                        data.pop("max_completion_tokens", None)
                        if path in {"completion", "infill"}:
                            data["n_predict"] = data.pop("max_tokens")
                if values or pool is not None:
                    body = json.dumps(data).encode()
    outgoing = client.build_request(request.method, destination, headers=headers, content=body or None)
    # Do not forward a cookie inherited from another legacy API request.
    outgoing.headers.pop("cookie", None)
    try:
        upstream = await send_unless_gone(client, outgoing, request)
        if upstream is None:
            return Response(status_code=499)
        request.state.inference_response = upstream
    except httpx.PoolTimeout:
        return JSONResponse({"error": {"message": "İstek kapasitesi dolu."}}, 503,
                            headers={"Retry-After": "5"})
    except httpx.TimeoutException:
        return JSONResponse({"error": {"message": "Model sunucusu zaman aşımına uğradı."}}, 504)
    except httpx.HTTPError:
        return JSONResponse({"error": {"message": "llama-swap servisine erişilemiyor."}}, 502)
    forwarded = {key: value for key, value in upstream.headers.items()
                 if key in {"content-type", "content-encoding", "cache-control",
                            "access-control-allow-origin", "access-control-allow-headers",
                            "access-control-allow-methods"}}
    if request.method == "HEAD" or upstream.status_code in (204, 304):
        await upstream.aclose()
        return Response(status_code=upstream.status_code, headers=forwarded)
    if upstream.is_stream_consumed:
        forwarded.pop("content-encoding", None)
        return Response(upstream.content, status_code=upstream.status_code, headers=forwarded)
    return StreamingResponse(upstream.aiter_raw(), status_code=upstream.status_code,
                             headers=forwarded, background=BackgroundTask(upstream.aclose))
