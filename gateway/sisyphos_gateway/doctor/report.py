"""The health report: measure everything at once, then judge. Holds no log text (spec §6)."""

import logging
import queue
import re
import threading
import time

from . import facts, journal
from .rules import judge
from .system import Unreadable

LOG = logging.getLogger(__name__)
WEEK = 7 * 24
DAY_SECONDS = 24 * 3600
SECONDS = 20.0  # for all readers together; the unit is stopped after 30 s and would answer nothing at all
WORKERS = 8
INCIDENT_SECONDS = 60
XID = re.compile(r"NVRM: Xid \(([^)]{1,40})\): (\d{1,4})\b")
KILLED = re.compile(r"out of memory: killed process", re.IGNORECASE)  # the whole machine, or one container's limit
DISK_TROUBLE = re.compile(r"\bI/O error\b|critical medium error|EXT4-fs error|\bnvme\d+: .{0,80}\b(?:timeout|resetting|is down)\b",
                          re.IGNORECASE)
# What the owner reads when a check could not be made.
CHECK_NAMES = {"machine": "genel durum", "disks": "diskler", "disk_health": "disk sağlığı", "memory": "bellek",
               "pressure": "yoğunluk", "processes": "süreçler", "failed_units": "servisler",
               "own_units": "Sisyphos servisleri", "panel": "panel", "restarts": "yeniden başlamalar",
               "links": "ağ kartları", "network_manager": "ağ yöneticisi", "routing": "ağ yolu", "names": "ad çözme",
               "driver_errors": "ağ sürücüleri", "gpus": "ekran kartları", "gpu_slots": "takılı ekran kartları", "models": "modeller",
               "containers": "konteynerler", "updates": "güncellemeler", "clock": "saat", "backup": "yedek", "oom_kills": "bellek taşması",
               "disk_errors": "disk hataları", "gpu_errors": "ekran kartı hataları", "gate": "dış kapı"}


def _driver_errors() -> list[dict]:
    """Kernel errors per network card, found by the card's address and not by its interface name. Only since the last
    boot: a card that a restart has cured must not be reported for another week."""
    found = []
    for link in facts.links():
        if not link["driver"]:
            continue
        errors = journal.kernel_errors(WEEK, f"_KERNEL_DEVICE=+{link['bus']}:{link['address']}", this_boot=True)
        if errors:
            found.append({"driver": link["driver"], "bus": link["bus"], "address": link["address"],
                          "count": len(errors), "last": journal.moment(errors[-1]["at"]),
                          "recent": errors[-1]["at"] >= time.time() - DAY_SECONDS})
    return found


def _kernel_count(pattern: re.Pattern, level: str = "error"):
    return lambda: sum(bool(pattern.search(item["message"])) for item in journal.kernel_errors(24, level=level))


def _gpu_errors() -> dict:
    """NVIDIA Xid events of the last day. The driver logs them as warnings, and one event writes many lines."""
    incidents, codes, last, seen = 0, set(), None, {}
    for item in journal.kernel_errors(24, level="warning"):
        match = XID.search(item["message"])
        if match is None:
            continue
        key = match.groups()
        if item["at"] - seen.get(key, -INCIDENT_SECONDS) >= INCIDENT_SECONDS:
            incidents += 1
        seen[key] = last = item["at"]
        codes.add(int(match.group(2)))
    return {"incidents": incidents, "codes": sorted(codes), "last": journal.moment(last) if codes else None}


READERS = {
    "machine": facts.machine, "disks": facts.disks, "disk_health": facts.disk_health, "memory": facts.memory,
    "pressure": facts.pressure, "processes": facts.processes, "failed_units": facts.failed_units,
    "own_units": facts.own_units, "panel": facts.panel, "restarts": journal.restarts, "links": facts.links,
    "network_manager": facts.manager_states, "routing": facts.routing, "names": facts.names,
    "driver_errors": _driver_errors, "gpus": facts.gpus, "gpu_slots": facts.gpu_slots, "models": facts.models,
    "containers": facts.containers,
    "updates": facts.updates, "clock": facts.clock, "backup": facts.backup, "oom_kills": _kernel_count(KILLED),
    "disk_errors": _kernel_count(DISK_TROUBLE, "warning"), "gpu_errors": _gpu_errors, "gate": facts.gate,
}


def measure(readers: dict, seconds: float = SECONDS) -> tuple[dict, list[dict]]:
    """(facts, what could not be read). One broken or slow reader never costs the others: what is not there in time is
    named, and the threads are daemons, so an unfinished one does not keep the process alive."""
    jobs, done = queue.SimpleQueue(), queue.SimpleQueue()
    for job in readers.items():
        jobs.put(job)

    def work() -> None:
        while True:
            try:
                name, reader = jobs.get_nowait()
            except queue.Empty:
                return
            try:
                done.put((name, reader(), None))
            except Unreadable as exc:
                done.put((name, None, str(exc)))
            except Exception:
                LOG.exception("reader %s failed", name)
                done.put((name, None, "beklenmeyen hata"))

    for _ in range(min(WORKERS, len(readers))):
        threading.Thread(target=work, daemon=True).start()
    end = time.monotonic() + seconds
    found, reasons = {}, {}
    while len(found) + len(reasons) < len(readers):
        try:
            name, value, reason = done.get(timeout=max(0.0, end - time.monotonic()))
        except queue.Empty:
            break
        if reason is None:
            found[name] = value
        else:
            reasons[name] = reason
    unknown = [{"check": name, "reason": reasons.get(name, "süre yetmedi")} for name in readers if name not in found]
    return found, unknown


def build(readers: dict | None = None) -> dict:
    found, unknown = measure(readers or READERS)
    machine = found.get("machine") or {}
    return {"version": 1, "at": time.strftime("%Y-%m-%d %H:%M:%S"), "findings": judge(found), "unknown": unknown,
            "numbers": {**machine, "memory": found.get("memory"), "pressure": found.get("pressure"),
                        "disks": found.get("disks"), "gpus": found.get("gpus"), "models": found.get("models")},
            # For the panel's wall screen. Not in "numbers": those go into the local model's prompt.
            "services": {"own": found.get("own_units"), "containers": found.get("containers"),
                         "backup": found.get("backup"), "gate": found.get("gate")}}
