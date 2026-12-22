"""Approved repairs (doctor D4): which finding has a remedy, and how it is run.

A remedy is a root-owned systemd unit without any input (deploy/systemd/sisyphos-repair-*.service). The gateway may start
exactly these (deploy/polkit/50-sisyphos-repair.rules) and nothing else. No model takes part: the finding decides.
"""

import asyncio
import logging
import time
from dataclasses import dataclass

from .doctor import client as doctor
from .doctorwatch import rests_on
from .errors import ApiError

LOG = logging.getLogger(__name__)
RUN_SECONDS = 40.0     # the edge gives up on an answer after 60
SETTLE_SECONDS = 12.0  # how long a restarted service may take to look healthy
LOOK_SECONDS = 2.0


@dataclass(frozen=True)
class Repair:
    unit: str
    title: str
    effect: str


ENGINE = Repair("sisyphos-repair-engine.service", "Model sunucusunu yeniden başlat",
                "Yüklü model bellekten düşer ve süren cevaplar kesilir. Sonraki soruda model yeniden yüklenir.")
SPEECH = Repair("sisyphos-repair-speech.service", "Ses servisini yeniden başlat", "Süren bir okuma ya da kayıt kesilir.")
SEARCH = Repair("sisyphos-repair-search.service", "Web aramasını yeniden başlat", "Birkaç saniye web araması yapılamaz.")
BACKUP = Repair("sisyphos-repair-backup.service", "Şimdi yedek al", "Yeni bir yedek alınır; eskilerden hangilerinin kalacağı her geceki gibi belirlenir.")
REMEDIES = {"own_service:llama-swap.service": ENGINE, "own_service:llama-swap-admin.service": ENGINE, "panel_down": ENGINE,
            "service_failed:sisyphos-speech.service": SPEECH, "container_bad:sisyphos-searxng": SEARCH, "backup": BACKUP}


def with_repairs(health: dict) -> dict:
    """The report for the phone's server screen: a finding with a remedy says what it would do."""
    def offer(finding: dict) -> dict | None:
        remedy = REMEDIES.get(finding["id"])
        return remedy and {"title": remedy.title, "effect": remedy.effect}
    return {**health, "findings": [{**finding, "repair": offer(finding)} for finding in health["findings"]]}


async def start_unit(unit: str) -> bool:
    process = await asyncio.create_subprocess_exec("systemctl", "--no-ask-password", "start", unit,
                                                   stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.DEVNULL)
    return await process.wait() == 0


class Repairs:
    """One at a time. The owner has just said yes on the phone; whether it is still needed is asked once more."""

    def __init__(self, *, ask_report=doctor.ask_report, start=start_unit, sleep=asyncio.sleep):
        self._ask_report, self._start, self._sleep = ask_report, start, sleep
        self._task: asyncio.Task | None = None
        self._asking = False

    async def run(self, finding: str, device: str, socket: str) -> tuple[str, dict]:
        """(fixed | still | failed | running, the report afterwards)"""
        remedy = REMEDIES.get(finding)
        if remedy is None:
            raise ApiError(422, "no_repair", "Bu sorunun uzaktan bir çaresi yok.")
        if self._asking or (self._task and not self._task.done()):
            raise ApiError(409, "repair_running", "Başka bir onarım sürüyor.")
        self._asking = True
        try:
            if finding not in _ids(await self._ask_report(socket)):
                raise ApiError(409, "repair_not_needed", "Bu sorun artık görünmüyor; hiçbir şey yapılmadı.")
            LOG.warning("repair %s for %s, approved on %s", remedy.unit, finding, device)
            self._task = asyncio.create_task(self._start(remedy.unit))
        finally:
            self._asking = False
        done, _ = await asyncio.wait([self._task], timeout=RUN_SECONDS)  # systemd goes on also when nobody waits
        ended = time.monotonic()
        result = "running" if not done else "still" if self._task.result() else "failed"
        while True:
            report = await self._ask_report(socket)
            if result == "still" and finding not in _ids(report) and rests_on(finding).isdisjoint(_blind(report)):
                result = "fixed"
            if result != "still" or time.monotonic() - ended > SETTLE_SECONDS:
                break
            await self._sleep(LOOK_SECONDS)
        LOG.warning("repair %s: %s", remedy.unit, result)
        return result, report


def _ids(report: dict) -> set[str]:
    return {finding["id"] for finding in report["findings"]}


def _blind(report: dict) -> set[str]:
    return {row["check"] for row in report["unknown"]}
