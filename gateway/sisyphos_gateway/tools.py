"""What the model may call: on the phone (spec §4, plan P4a T1, T2, T10, T11) and on this server (doctor D3).

The gateway owns what the model sees (function name, description, schema). The phone owns risk, permissions and
execution, and decides on its own; `risk` here only feeds the proposal event and the gateway's timeout.
"""

import json
import math
from dataclasses import dataclass

from .doctor.tools import SCHEMAS as DOCTOR_TOOLS
from .prompt import _strip_control_tokens

RESULT_LIMIT = 16 * 1024  # bytes of compact UTF-8 JSON (spec §11.9)
MAX_DEPTH = 32
SUMMARY_CHARS = 200
EMPTY_OBJECT = {"type": "object", "properties": {}, "additionalProperties": False}


@dataclass(frozen=True)
class ToolSpec:
    name: str  # protocol name, e.g. "device.status"
    wire: str  # OpenAI function name, e.g. "device_status": function names cannot hold dots (T1)
    version: int
    risk: str  # low | sensitive | critical
    description: str  # Turkish, for the model, like the system prompt
    parameters: dict  # JSON schema of the arguments (an object)
    untrusted: bool = False  # results carry outside text: the rest of the run is tainted (spec §11.1)
    sensitive: bool = False  # results carry personal data: the answer is sensitive_origin (spec §11.4)
    where: str = "phone"  # phone: proposed to the device; server: the doctor answers, nobody is asked


REGISTRY: dict[str, ToolSpec] = {spec.name: spec for spec in (
    ToolSpec("device.status", "device_status", 1, "low",
             "Telefonun pil yüzdesini, şarj durumunu, ağ türünü ve zil kipini (normal, titreşim, sessiz) okur. "
             "Kullanıcı pilini, şarjını, bağlantısını ya da telefonunun sessizde olup olmadığını sorarsa kullan.",
             EMPTY_OBJECT),
    ToolSpec("device.time", "device_time", 1, "low",
             "Telefonun saat dilimini ve yerel saatini okur. Kullanıcı kendi yerel saatini ya da saat dilimini "
             "sorarsa kullan.",
             EMPTY_OBJECT),
    # Log lines are written by whoever can write a log, and they describe the owner's own machine.
    *(ToolSpec(name, name.replace(".", "_"), 1, "low", text, parameters, untrusted=True, sensitive=True, where="server")
      for name, (text, parameters) in DOCTOR_TOOLS.items()),
)}


def by_wire(name: str) -> ToolSpec | None:
    return next((spec for spec in REGISTRY.values() if spec.wire == name), None)


def schemas(offered: dict) -> list[dict]:
    """The OpenAI `tools` for what this device offers: same name and version, in registry order."""
    return [{"type": "function", "function": {"name": spec.wire, "description": spec.description,
                                              "parameters": spec.parameters}}
            for spec in REGISTRY.values()
            if spec.name in offered and offered[spec.name].version == spec.version]


_TYPES = {"string": (str,), "integer": (int,), "number": (int, float), "boolean": (bool,)}


def valid_arguments(schema: dict, args) -> bool:
    """The subset of JSON Schema the registry uses: typed properties, `required`, `enum`, `maxLength`, and never a
    field the schema does not name (spec §11.7)."""
    if not isinstance(args, dict):
        return False
    properties = schema.get("properties", {})
    if any(key not in properties for key in args) or any(key not in args for key in schema.get("required", [])):
        return False
    for key, value in args.items():
        rule = properties[key]
        kind = rule.get("type")
        if kind not in _TYPES or not isinstance(value, _TYPES[kind]):
            return False
        if isinstance(value, bool) and kind != "boolean":
            return False  # bool is an int in Python, never in JSON Schema
        if "enum" in rule and value not in rule["enum"]:
            return False
        if isinstance(value, str) and len(value) > rule.get("maxLength", 1024):
            return False
    return True


def clean_result(value, depth: int = 0):
    """A JSON value with control tokens and lone surrogates removed from every string, keys included (T10)."""
    if depth > MAX_DEPTH:
        return None
    if isinstance(value, str):
        return _strip_control_tokens(value.encode("utf-8", "replace").decode("utf-8"))
    if value is None or isinstance(value, (bool, int)):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, list):
        return [clean_result(item, depth + 1) for item in value]
    if isinstance(value, dict):
        return {clean_result(str(key), depth + 1): clean_result(item, depth + 1) for key, item in value.items()}
    return clean_result(str(value), depth)


def compact(value) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def _size(text: str) -> int:
    return len(text.encode("utf-8"))


def _envelope(partial: str) -> dict:
    return {"truncated": True, "partial": partial}


def bound_result(value):
    """The value itself when its compact JSON fits in 16 KiB, else an envelope with the longest code-point prefix of
    that JSON text that fits. Always valid UTF-8 and valid JSON (spec §11.9)."""
    text = compact(value)
    if _size(text) <= RESULT_LIMIT:
        return value
    low, high = 0, len(text)
    while low < high:
        middle = (low + high + 1) // 2
        if _size(compact(_envelope(text[:middle]))) <= RESULT_LIMIT:
            low = middle
        else:
            high = middle - 1
    return _envelope(text[:low])


def summarize(status: str, value, sensitive: bool) -> str:
    """What tool_proposals keeps of an outcome (T11): never a sensitive result, never more than 200 characters."""
    if status != "ok" or value is None:
        return status
    text = compact(value)
    if sensitive:
        return f"ok, {_size(text)} bayt"
    return text if len(text) <= SUMMARY_CHARS else text[: SUMMARY_CHARS - 1] + "…"
