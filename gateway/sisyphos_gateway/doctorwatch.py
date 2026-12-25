"""The doctor speaks up by itself: once an hour its report is read, and what is serious becomes an alert on the phone.

It uses the monitor's alerts (one open alert per rule and subject), so the phone's notifications, its server screen and
"Neden?" work without anything new. Without a model, and nothing here changes the server.
"""

import asyncio
import logging
from pathlib import Path

from .doctor import client
from .monitor import alert_view

LOG = logging.getLogger(__name__)
RULE = "doctor"
FIRST_SECONDS = 180.0  # after a start of the machine services need a moment
EVERY_SECONDS = 3600.0
CONFIRM_SECONDS = 60.0
# Which checks a finding rests on: an alert is only over when these could be looked at and found nothing.
RESTS_ON = {"own_service": ("own_units",), "service_failed": ("failed_units",), "service_flapping": ("restarts",),
            "disk_full": ("disks",), "disk_health": ("disk_health",), "disk_errors": ("disk_errors",),
            "oom_kill": ("oom_kills",), "gpu_error": ("gpu_errors",),
            "gpu_missing": ("gpus", "gpu_slots"), "gpu_slowed": ("gpus",), "net_down": ("routing",),
            "dns_down": ("routing", "names"), "container_bad": ("containers",), "clock": ("clock",), "backup": ("backup",)}
# Left to the report: what the owner's own programs do (busy_process), what comes and goes (memory_low, io_stall), what
# is a nuisance and not a danger (net_mismatch, driver_errors). gpu_hot and panel_down are the monitor's own alerts.


def _kind(finding_id: str) -> str:
    return finding_id.partition(":")[0]


def rests_on(finding_id: str) -> set[str]:
    return set(RESTS_ON.get(_kind(finding_id), ()))


def _mount_of(path: Path) -> str:
    while not path.is_mount():
        path = path.parent
    return str(path)


class DoctorWatch:
    def __init__(self, *, store, bus, settings, ask_report=client.ask_report, sleep=asyncio.sleep):
        self._store = store
        self._bus = bus
        self._settings = settings
        self._ask_report = ask_report
        self._sleep = sleep

    async def run(self) -> None:
        await self._sleep(FIRST_SECONDS)
        while True:
            try:
                await self.look()
            except client.DoctorUnavailable as exc:
                LOG.warning("doctor watch: %s", exc)  # nothing is known, so nothing opens and nothing closes
            except Exception:
                LOG.exception("doctor watch failed")
            await self._sleep(EVERY_SECONDS)

    async def look(self) -> None:
        report = await self._report()
        known = {alert["subject"] for alert in self._store.open_alerts() if alert["rule"] == RULE}
        if set(self._serious(report)) - known:
            # Something new: only what is still there a minute later is worth a notification.
            await self._sleep(CONFIRM_SECONDS)
            earlier, report = report, await self._report()
            serious = {key: value for key, value in self._serious(report).items()
                       if key in known or key in self._serious(earlier)}
        else:
            serious = self._serious(report)
        for subject, finding in serious.items():
            alert = self._store.open_alert(RULE, subject, finding["severity"], finding["title"],
                                           f"{finding['evidence']} {finding['advice']}")
            if alert:
                self._bus.publish("monitor.alert", alert_view(alert))
        blind = {row["check"] for row in report["unknown"]}
        present = {finding["id"] for finding in report["findings"]}
        for subject in known - present:
            if blind.isdisjoint(rests_on(subject)):
                alert = self._store.resolve_alert(RULE, subject)
                if alert:
                    self._bus.publish("monitor.resolved", alert_view(alert))

    async def _report(self) -> dict:
        return await self._ask_report(self._settings.doctor_socket)

    def _serious(self, report: dict) -> dict[str, dict]:
        models = f"disk_full:{_mount_of(self._settings.model_disk)}"  # the monitor watches this disk itself
        return {finding["id"]: finding for finding in report["findings"]
                if _kind(finding["id"]) in RESTS_ON and finding["severity"] in ("critical", "warning")
                and finding["id"] != models}
