"""Log lines, grouped. Every query goes through an index of the journal (level, unit, kernel device, message id):
a free-text search over 30 days did not finish in two minutes here, an indexed one takes under 0.1 s."""

import json
import re
import time

from .clean import clean
from .system import run

LEVELS = {"error": "3", "warning": "4", "all": "7"}
MAX_LINES = 20_000
READ_SECONDS = 10.0
RESTART_ID = "5eb03494b6584870a536b337290809b2"  # systemd: "Scheduled restart job, restart counter is at N"
_VARIES = re.compile(r"0x[0-9a-fA-F]+|[0-9a-fA-F]{8,}|\d+")
_FIELDS = "MESSAGE,SYSLOG_IDENTIFIER,_SYSTEMD_UNIT,UNIT,USER_UNIT"


def entries(*matches: str, hours: int, level: str = "all", limit: int = MAX_LINES) -> tuple[list[dict], bool]:
    """(entries oldest first, whether older ones were left out). `matches` are fixed options or FIELD=value."""
    out = run("journalctl", "-q", "-o", "json", "--no-pager", f"--output-fields={_FIELDS}", f"--since=-{int(hours)}h",
              f"--lines={int(limit)}", f"--priority={LEVELS[level]}", *matches, timeout=READ_SECONDS)
    lines = [line for line in out.split("\n") if line]  # not splitlines(): a message may hold U+2028 or U+0085
    found = []
    for line in lines:
        try:
            item = json.loads(line)
            found.append({"at": int(item["__REALTIME_TIMESTAMP"]) // 1_000_000,
                          "message": item["MESSAGE"] if isinstance(item.get("MESSAGE"), str) else "(metin değil ya da çok uzun)",
                          "source": str(item.get("SYSLOG_IDENTIFIER") or item.get("_SYSTEMD_UNIT") or "?"),
                          "unit": str(item.get("UNIT") or item.get("USER_UNIT") or item.get("_SYSTEMD_UNIT") or "")})
        except (ValueError, KeyError, TypeError):
            continue
    return found, len(lines) >= limit


def moment(at: float) -> str:
    return time.strftime("%Y-%m-%d %H:%M", time.localtime(at))


def groups(found: list[dict], *, contains: str | None = None, keep: int = 12) -> dict:
    """Lines that differ only in numbers become one group. The most frequent groups come first."""
    needle = contains.casefold() if contains else None
    grouped: dict[tuple[str, str], dict] = {}
    lines = 0
    for item in found:
        if needle and needle not in item["message"].casefold() and needle not in item["source"].casefold():
            continue
        lines += 1
        key = (item["source"], _VARIES.sub("#", item["message"][:400])[:160])
        group = grouped.get(key)
        if group is None:
            grouped[key] = {"source": clean(item["source"], 60), "count": 1, "first": item["at"], "last": item["at"],
                            "example": item["message"]}
        else:
            group["count"] += 1
            group["last"] = max(group["last"], item["at"])
    top = sorted(grouped.values(), key=lambda g: (-g["count"], -g["last"]))[:keep]
    return {"lines": lines, "kinds": len(grouped),
            "groups": [{**g, "first": moment(g["first"]), "last": moment(g["last"]), "example": clean(g["example"])}
                       for g in top]}


def search(*matches: str, hours: int, level: str, contains: str | None = None, keep: int = 12) -> dict:
    found, truncated = entries(*matches, hours=hours, level=level)
    result = {"level": level, "asked_hours": hours, **groups(found, contains=contains, keep=keep)}
    if truncated:  # "nothing found" must not be read as "nothing happened"
        result["truncated"] = True
        result["covers_from"] = moment(found[0]["at"]) if found else None
    return result


def restarts(hours: int = 1) -> dict[str, int]:
    """Automatic restarts per system unit, from systemd's own message id: the doctor keeps no state between questions.
    Only entries of process 1 count, because any local process may write to the journal with that id."""
    found, _ = entries(f"MESSAGE_ID={RESTART_ID}", "_PID=1", hours=hours, limit=2000)
    counts: dict[str, int] = {}
    for item in found:
        unit = clean(item["unit"], 120)
        counts[unit] = counts.get(unit, 0) + 1
    return counts


def kernel_errors(hours: int = 24, *extra: str, this_boot: bool = False, level: str = "error") -> list[dict]:
    boot = "--boot=0" if this_boot else "--boot=all"
    return entries("--dmesg", boot, *extra, hours=hours, level=level, limit=5000)[0]
