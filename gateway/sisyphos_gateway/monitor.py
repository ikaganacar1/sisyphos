"""Server snapshot for the phone and alert rules (spec §9)."""

import asyncio
import logging
import math
import shutil
import time
from collections import deque

from .limits import DISK_LOW_BYTES, DISK_RESOLVE_BYTES, HOT_CELSIUS
from .store import utcnow
from .upstream import UpstreamError

LOG = logging.getLogger(__name__)
HOLD_SECONDS = 60.0
IDLE_STATES = {"unloaded", "stopped", "unknown"}
LOAD_SAMPLES = 36  # what the phone draws: six minutes at the usual ten seconds


def _number(value) -> float | None:
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def gpu_view(row: dict) -> dict:
    return {"index": int(row["index"]), "name": row.get("name"), "temp_c": _number(row.get("temperature")),
            "mem_used_mib": _number(row.get("used")), "mem_total_mib": _number(row.get("total")),
            "util_pct": _number(row.get("utilization")), "power_w": _number(row.get("power"))}


def alert_view(alert: dict) -> dict:
    return {"alert_id": alert["id"], "rule": alert["rule"], "subject": alert["subject"], "level": alert["level"],
            "title": alert["title"], "body": alert["body"], "opened_at": alert["opened_at"],
            "resolved_at": alert["resolved_at"]}


class Monitor:
    def __init__(self, *, upstream, store, bus, settings, runs_active=lambda: 0,
                 clock=time.monotonic, disk_usage=shutil.disk_usage):
        self._upstream = upstream
        self._store = store
        self._bus = bus
        self._settings = settings
        self._runs_active = runs_active
        self._clock = clock
        self._disk_usage = disk_usage
        self._since: dict[tuple[str, str], float] = {}
        self._load: dict[int, deque] = {}
        self.snapshot = {"gpus": [], "running": [], "gateway_inflight": 0, "router_online": False, "alerts": [],
                         "disk_free_bytes": None, "sampled_at": None, "load": self._load_view()}

    async def run(self) -> None:
        while True:
            try:
                await self.tick()
            except Exception:
                LOG.exception("monitor tick failed")
            await asyncio.sleep(self._settings.monitor_interval)

    async def tick(self) -> None:
        now = self._clock()
        panel_ok, swap_ok = True, True
        overview: dict = {"gpus": []}
        states: dict = {}
        try:
            overview = await self._upstream.overview()
        except UpstreamError:
            panel_ok = False
        try:
            states = await self._upstream.status()
        except UpstreamError:
            swap_ok = False
        online = panel_ok and swap_ok
        loading = None
        try:
            loading = await self._upstream.loading()
        except UpstreamError:
            pass
        gpus = []
        for row in overview.get("gpus", []):
            try:
                gpus.append(gpu_view(row))
            except (KeyError, TypeError, ValueError):
                LOG.warning("skipping GPU row without a usable index: %r", row)

        if not panel_ok:
            cause = "Panel yanıt vermiyor."
        else:
            cause = "llama-swap yanıt vermiyor."
        self._rule("router_down", "router", not online, now, True, "critical", "Sisyphos'a ulaşılamıyor",
                   f"{cause} 60 saniyedir sürüyor.")
        seen = set()
        for gpu in gpus:
            seen.add(f"gpu{gpu['index']}")
            hot = gpu["temp_c"] is not None and gpu["temp_c"] >= HOT_CELSIUS
            self._rule("gpu_hot", f"gpu{gpu['index']}", hot, now, True, "warning", f"GPU{gpu['index']} çok sıcak",
                       f"GPU{gpu['index']} {gpu['temp_c'] or 0:.0f} °C.")
        for rule, subject in [k for k in self._since if k[0] == "gpu_hot" and k[1] not in seen]:
            del self._since[(rule, subject)]
        if panel_ok:
            for alert in self._store.open_alerts():
                if alert["rule"] == "gpu_hot" and alert["subject"] not in seen:
                    resolved = self._store.resolve_alert("gpu_hot", alert["subject"])
                    if resolved:
                        self._bus.publish("monitor.resolved", alert_view(resolved))
        if loading is not None:
            failed = {item["model"] for item in loading.get("items", [])
                      if item.get("model") and item.get("state") == "failed"}
            tracked = {a["subject"] for a in self._store.open_alerts() if a["rule"] == "model_load_failed"}
            for model in failed | tracked:
                self._rule("model_load_failed", model, model in failed, now, False, "warning", "Model yüklenemedi",
                           f"{model} başlatılamadı.")
        free = None
        try:
            free = (await asyncio.to_thread(self._disk_usage, self._settings.model_disk)).free
        except OSError:
            LOG.warning("model disk cannot be read", exc_info=True)
        if free is None:
            low, body = True, "Model diski okunamıyor (bağlı olmayabilir)."
        else:
            was_open = any(a["rule"] == "disk_low" for a in self._store.open_alerts())
            low = free < (DISK_RESOLVE_BYTES if was_open else DISK_LOW_BYTES)
            body = f"Model diskinde {free / 1024 ** 3:.0f} GiB boş alan kaldı."
        self._rule("disk_low", "models", low, now, False, "warning", "Disk dolmak üzere", body)
        self._remember_load(gpus)

        self.snapshot = {
            "gpus": gpus,
            "running": [{"model": name, "state": state} for name, state in states.items() if state not in IDLE_STATES],
            "gateway_inflight": self._runs_active(),
            "router_online": online,
            "alerts": [alert_view(a) for a in self._store.open_alerts()],
            "disk_free_bytes": free,
            "sampled_at": utcnow(),
            "load": self._load_view(),
        }

    def _remember_load(self, gpus: list[dict]) -> None:
        for gpu in gpus:
            if gpu["util_pct"] is not None:
                self._load.setdefault(gpu["index"], deque(maxlen=LOAD_SAMPLES)).append(round(gpu["util_pct"]))

    def _load_view(self) -> dict:
        """The load of each card in the last samples, newest last. Kept in memory only."""
        return {"every_s": self._settings.monitor_interval,
                "gpus": [{"index": index, "util_pct": list(values)} for index, values in sorted(self._load.items())]}

    def _rule(self, rule, subject, active, now, hold, level, title, body) -> None:
        key = (rule, subject)
        if not active:
            self._since.pop(key, None)
            alert = self._store.resolve_alert(rule, subject)
            if alert:
                self._bus.publish("monitor.resolved", alert_view(alert))
            return
        started = self._since.setdefault(key, now)
        if hold and now - started < HOLD_SECONDS:
            return
        alert = self._store.open_alert(rule, subject, level, title, body)
        if alert:
            self._bus.publish("monitor.alert", alert_view(alert))
