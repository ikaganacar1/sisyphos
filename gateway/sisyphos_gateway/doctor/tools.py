"""The three read-only tools a local model may call (spec §5.2). Arguments are judged here, inside the doctor, whoever
asked. Results hold log text, so callers must treat them as untrusted."""

import json
import re

from . import facts, journal
from .clean import clean
from .report import KILLED, measure
from .system import Unreadable, run

RESULT_LIMIT = 16 * 1024
UNIT = re.compile(r"[A-Za-z0-9][A-Za-z0-9:_.@\-]{0,119}")
MAX_HOURS = 30 * 24
UNFILTERED_ALL_HOURS = 6  # level=all of the whole system: 20 000 lines cover only hours, so do not pretend more
WEEK = 7 * 24
TOPICS = ("cpu", "memory", "disk", "gpu", "network", "services", "containers", "models", "updates")
SERVICE_FIELDS = ("Id", "Description", "LoadState", "ActiveState", "SubState", "Result", "NRestarts", "ExecMainStatus",
                  "ActiveEnterTimestamp", "MemoryCurrent", "UnitFileState")


class BadRequest(ValueError):
    """The message is short English for the model, so that it can correct the call."""


def _object(properties: dict, required: tuple[str, ...] = ()) -> dict:
    return {"type": "object", "properties": properties, "required": list(required), "additionalProperties": False}


SCHEMAS = {
    "server.check": ("Sunucunun bir konusunu ayrıntılı inceler ve o konuyla ilgili günlük hatalarını da getirir. Belirli bir "
                     "sorun için önce bunu kullan.",
                     _object({"topic": {"type": "string", "enum": list(TOPICS)}}, ("topic",))),
    "server.service": ("Bir systemd servisinin durumunu ve son 24 saatteki uyarı ve hatalarını getirir.",
                       _object({"unit": {"type": "string", "description": "servis adı, ör. llama-swap.service"}},
                               ("unit",))),
    "server.logs": ("Sistem günlüğünde arar, benzer satırları gruplar. truncated: true ise daha eski satırlar okunmadı.",
                    _object({"level": {"type": "string", "enum": list(journal.LEVELS)},
                             "hours": {"type": "integer", "minimum": 1, "maximum": MAX_HOURS},
                             "unit": {"type": "string", "description": "yalnız bu servis (isteğe bağlı)"},
                             "contains": {"type": "string", "maxLength": 80,
                                          "description": "satırda ya da kaynağında geçen düz metin (isteğe bağlı)"}},
                            ("level", "hours"))),
}


def _unit(value) -> str:
    if not isinstance(value, str) or not UNIT.fullmatch(value):
        raise BadRequest("unit must be a plain systemd unit name")
    return value if "." in value else value + ".service"


def _processes_by(key: str) -> list[dict]:
    return sorted(facts.processes(), key=lambda p: -p[key])[:8]


def _network_errors() -> list[dict]:
    """The step the model missed when it had to do it alone: card → kernel device → that device's own errors."""
    return [{"interface": link["name"], "driver": link["driver"],
             **journal.groups(journal.kernel_errors(WEEK, f"_KERNEL_DEVICE=+{link['bus']}:{link['address']}",
                                                    this_boot=True), keep=6)}
            for link in facts.links() if link["driver"]]


def _kernel(pattern: re.Pattern, level: str = "error"):
    def read() -> dict:
        return journal.groups([i for i in journal.kernel_errors(WEEK, level=level) if pattern.search(i["message"])], keep=6)
    return read


CHECKS = {
    "cpu": {"machine": facts.machine, "pressure": facts.pressure, "top": lambda: _processes_by("cores_now")},
    "memory": {"memory": facts.memory, "pressure": facts.pressure, "top": lambda: _processes_by("memory_mb"),
               "killed": _kernel(KILLED)},
    "disk": {"disks": facts.disks, "health": facts.disk_health, "pressure": facts.pressure,
             "errors": _kernel(re.compile(r"\bnvme\d+: |ext4-fs|i/o error|medium error|\bata\d", re.IGNORECASE), "warning")},
    "gpu": {"gpus": facts.gpus, "cards_plugged_in": facts.gpu_slots, "models": facts.models, "errors": _kernel(re.compile("NVRM"), "warning")},
    "network": {"cards": facts.links, "routing": facts.routing, "names": facts.names, "network_manager": facts.manager_states,
                "driver_errors": _network_errors,
                "manager_log": lambda: journal.search("--unit=NetworkManager.service", hours=24, level="warning", keep=6)},
    "services": {"failed": facts.failed_units, "sisyphos": facts.own_units, "restarts_last_hour": journal.restarts,
                 "errors": lambda: journal.search(hours=24, level="error", keep=10)},
    "containers": {"containers": facts.containers},
    # llama-swap logs a failed start at the normal level, so it needs its own search to be seen among the rest.
    "models": {"models": facts.models,
               "failures": lambda: journal.search("--unit=llama-swap.service", hours=24, level="all", contains="failed",
                                                  keep=6),
               "log": lambda: journal.search("--unit=llama-swap.service", hours=24, level="all", keep=14)},
    "updates": {"updates": facts.updates},
}


def check(topic) -> dict:
    if not isinstance(topic, str) or topic not in CHECKS:
        raise BadRequest("topic must be one of: " + ", ".join(TOPICS))
    found, unknown = measure(CHECKS[topic])
    return {"topic": topic, **found, **({"unknown": unknown} if unknown else {})}


def service(unit) -> dict:
    unit = _unit(unit)
    out = run("systemctl", "show", "--no-pager", "--property=" + ",".join(SERVICE_FIELDS), "--", unit)
    state = dict(line.split("=", 1) for line in out.splitlines() if "=" in line)
    if state.get("LoadState") == "not-found":
        return {"unit": unit, "error": "not a system service; it may belong to the desktop session, whose log lines "
                                       "server.logs finds with contains"}
    return {"unit": unit, "state": {k: clean(v, 160) for k, v in state.items()},
            "log": journal.search(f"--unit={unit}", hours=24, level="warning")}


def logs(level, hours, unit=None, contains=None) -> dict:
    if not isinstance(level, str) or level not in journal.LEVELS:
        raise BadRequest("level must be error, warning or all")
    if type(hours) is not int or not 1 <= hours <= MAX_HOURS:
        raise BadRequest(f"hours must be a whole number from 1 to {MAX_HOURS}")
    if contains is not None and (not isinstance(contains, str) or not 1 <= len(contains) <= 80):
        raise BadRequest("contains must be 1 to 80 characters")
    matches = [f"--unit={_unit(unit)}"] if unit is not None else []
    if level == "all" and unit is None and hours > UNFILTERED_ALL_HOURS:
        raise BadRequest(f"level=all without a unit reads at most {UNFILTERED_ALL_HOURS} hours; name a unit or use warning")
    return journal.search(*matches, hours=hours, level=level, contains=contains)


HANDLERS = {"server.check": check, "server.service": service, "server.logs": logs}


def _size(value) -> int:
    return len(json.dumps(value, ensure_ascii=False).encode())


def _shrink(value: dict) -> dict:
    """Drop the least frequent log groups, then the longest lists' tails, until the result fits."""
    def lists(node):
        if isinstance(node, dict):
            for child in node.values():
                yield from lists(child)
        elif isinstance(node, list):
            yield node
            for child in node:
                yield from lists(child)
    while _size(value) > RESULT_LIMIT:
        longest = max((found for found in lists(value) if found), key=_size, default=None)
        if longest is None:
            return {"error": "result too large"}
        del longest[max(1, len(longest) // 2) if len(longest) > 1 else 0:]
        value["shortened"] = True
    return value


def call(name, arguments) -> dict:
    """One tool call. Always a dict; a call that cannot run gives {"error": ...}, never an exception."""
    if not isinstance(name, str) or name not in HANDLERS:
        return {"error": "unknown tool"}
    allowed = SCHEMAS[name][1]
    if not isinstance(arguments, dict) or set(arguments) - set(allowed["properties"]):
        return {"error": "unknown argument; allowed: " + ", ".join(allowed["properties"])}
    if missing := [key for key in allowed["required"] if key not in arguments]:
        return {"error": "missing argument: " + ", ".join(missing)}
    try:
        return _shrink(HANDLERS[name](**arguments))
    except BadRequest as exc:
        return {"error": str(exc)}
    except Unreadable as exc:
        return {"error": f"okunamadı: {exc}"}
