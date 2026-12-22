"""The health report: measure everything at once, then judge. Holds no log text (spec §6)."""

import logging
import time
from concurrent.futures import ThreadPoolExecutor

from . import facts, journal
from .rules import judge
from .system import Unreadable

LOG = logging.getLogger(__name__)
WEEK = 7 * 24
DAY_SECONDS = 24 * 3600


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


def _kernel_count(needle: str) -> int:
    return sum(needle in item["message"] for item in journal.kernel_errors(24))


READERS = {
    "machine": facts.machine, "disks": facts.disks, "disk_health": facts.disk_health, "memory": facts.memory,
    "pressure": facts.pressure, "processes": facts.processes, "failed_units": facts.failed_units,
    "own_units": facts.own_units, "panel": facts.panel, "restarts": journal.restarts, "links": facts.links, "routing": facts.routing,
    "driver_errors": _driver_errors, "gpus": facts.gpus, "models": facts.models, "containers": facts.containers,
    "updates": facts.updates, "clock": facts.clock,
    "oom_kills": lambda: _kernel_count("Out of memory: Killed process"), "gpu_errors": lambda: _kernel_count("NVRM: Xid"),
}


def measure(readers: dict) -> tuple[dict, list[dict]]:
    """(facts, what could not be read). One broken reader never costs the others."""
    found, unknown = {}, []
    with ThreadPoolExecutor(max_workers=8) as pool:
        waiting = {name: pool.submit(reader) for name, reader in readers.items()}
    for name, future in waiting.items():
        try:
            found[name] = future.result()
        except Unreadable as exc:
            unknown.append({"check": name, "reason": str(exc)})
        except Exception:
            LOG.exception("reader %s failed", name)
            unknown.append({"check": name, "reason": "beklenmeyen hata"})
    return found, unknown


def build(readers: dict | None = None) -> dict:
    found, unknown = measure(readers or READERS)
    machine = found.get("machine") or {}
    return {"version": 1, "at": time.strftime("%Y-%m-%d %H:%M:%S"), "findings": judge(found), "unknown": unknown,
            "numbers": {**machine, "memory": found.get("memory"), "pressure": found.get("pressure"),
                        "disks": found.get("disks"), "gpus": found.get("gpus"), "models": found.get("models")}}
