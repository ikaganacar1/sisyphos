"""The server part of a run (doctor D3): what the phone shows of the doctor's report, and the words for what was looked at.

The doctor itself is another service behind a unix socket (doctor/client.py). It only reads; a tool call needs nobody's
approval and is no proposal.
"""

from .doctor.clean import clean
from .doctor.report import CHECK_NAMES

READING = "Sunucu inceleniyor."
NO_SERVER_TOOLS = "Bu model araç kullanamıyor; yalnız rapora bakarak cevap verecek."
UNAVAILABLE = "server_doctor_unavailable"
NAME_CHARS = 60
TOPICS = {"cpu": "işlemci", "memory": "bellek", "disk": "disk", "gpu": "ekran kartı", "network": "ağ",
          "services": "servisler", "containers": "konteynerler", "models": "modeller", "updates": "güncellemeler"}
_FINDING = ("id", "severity", "title", "evidence", "advice")


def health(report: dict) -> dict:
    """The report as it is saved with the answer and shown on the phone: no numbers, and names a person can read."""
    return {"at": report["at"], "findings": [{key: finding[key] for key in _FINDING} for finding in report["findings"]],
            "unknown": [{"name": CHECK_NAMES.get(row["check"], row["check"]), "reason": row["reason"]}
                        for row in report["unknown"]],
            "checks": [], "error": None}


def no_health(message: str) -> dict:
    """The doctor could not be asked. Saved like a report, so that it never looks like "no problem" later."""
    return {"at": None, "findings": [], "unknown": [], "checks": [], "error": message}


def describe(name: str, arguments: dict) -> str:
    """What one tool call looked at, for the status line and "Baktıkları". The arguments are the model's own words."""
    def word(key: str) -> str:
        value = arguments.get(key)
        return clean(value, NAME_CHARS) if isinstance(value, str) else ""

    if name == "server.check":
        return TOPICS.get(word("topic"), word("topic")) or "sunucu"
    if name == "server.service":
        return word("unit") or "servis"
    details = ", ".join(filter(None, (word("unit"), word("contains"))))
    return f"günlük ({details})" if details else "günlük"
