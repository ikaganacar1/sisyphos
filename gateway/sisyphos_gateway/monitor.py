"""Server snapshot for the phone and alert rules (spec §9)."""

import asyncio
import logging
import shutil
import time

from .store import utcnow
from .upstream import UpstreamError

LOG = logging.getLogger(__name__)
HOT_CELSIUS = 85.0
HOLD_SECONDS = 60.0
DISK_LOW_BYTES = 20 * 1024 ** 3
IDLE_STATES = {"unloaded", "stopped", "unknown"}


def _number(value) -> float | None:
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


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
        self.snapshot = {"gpus": [], "running": [], "gateway_inflight": 0, "router_online": False, "alerts": [],
                         "sampled_at": None}

    async def run(self) -> None:
        while True:
            try:
                await self.tick()
            except Exception:
                LOG.exception("monitor tick failed")
            await asyncio.sleep(self._settings.monitor_interval)

    async def tick(self) -> None:
        now = self._clock()
        try:
            overview = await self._upstream.overview()
            states = await self._upstream.status()
            online = True
        except UpstreamError:
            overview, states, online = {"gpus": []}, {}, False
        try:
            loading = await self._upstream.loading()
        except UpstreamError:
            loading = {"items": []}
        gpus = [gpu_view(row) for row in overview.get("gpus", [])]

        self._rule("router_down", "router", not online, now, True, "critical", "Sisyphos'a ulaşılamıyor",
                   "Panel ya da llama-swap 60 saniyedir yanıt vermiyor.")
        for gpu in gpus:
            hot = gpu["temp_c"] is not None and gpu["temp_c"] >= HOT_CELSIUS
            self._rule("gpu_hot", f"gpu{gpu['index']}", hot, now, True, "warning", f"GPU{gpu['index']} çok sıcak",
                       f"GPU{gpu['index']} {gpu['temp_c'] or 0:.0f} °C.")
        failed = {item["model"] for item in loading.get("items", []) if item.get("state") == "failed"}
        tracked = {a["subject"] for a in self._store.open_alerts() if a["rule"] == "model_load_failed"}
        for model in failed | tracked:
            self._rule("model_load_failed", model, model in failed, now, False, "warning", "Model yüklenemedi",
                       f"{model} başlatılamadı.")
        free = self._disk_usage(self._settings.model_disk).free
        self._rule("disk_low", "models", free < DISK_LOW_BYTES, now, False, "warning", "Disk dolmak üzere",
                   f"Model diskinde {free / 1024 ** 3:.0f} GiB boş alan kaldı.")

        self.snapshot = {
            "gpus": gpus,
            "running": [{"model": name, "state": state} for name, state in states.items() if state not in IDLE_STATES],
            "gateway_inflight": self._runs_active(),
            "router_online": online,
            "alerts": [alert_view(a) for a in self._store.open_alerts()],
            "sampled_at": utcnow(),
        }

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
