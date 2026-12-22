"""Outside text (log lines, process and unit names) made safe to pass on: one line, no hidden characters, no secrets.

Masking is best effort and every pattern is linear. The boundary is elsewhere: results only reach local models and the
owner (spec §6).
"""

import re

MASK = "[gizlendi]"
_ANSI = re.compile(r"\x1b\[[0-9;?]{0,16}[ -/]{0,2}[@-~]")
_HIDDEN = re.compile("[\x00-\x08\x0b-\x1f\x7f-\x9f\u200b-\u200f\u202a-\u202e\u2060-\u2069\ufeff]")
_COMMAND = re.compile(r"(COMMAND=|CMD \().*", re.DOTALL)  # sudo and cron log whole command lines
_ALWAYS = re.compile(r"(?i)((?:password|passwd|parola|secret|credential)[\w.\-]{0,20}[\"']?\s{0,3}[=:]\s{0,3}[\"']?)"
                     r"([^\s\"',;&]+)")
_UNLESS_NUMBER = re.compile(r"(?i)((?:token|api[_\-]?key|access[_\-]?key|private[_\-]?key)[\w.\-]{0,20}[\"']?"
                            r"\s{0,3}[=:]\s{0,3}[\"']?)([^\s\"',;&]+)")
_AUTH = re.compile(r"(?i)\b(bearer|basic)\s{1,3}[A-Za-z0-9+/=._~\-]{8,}")
_URL_LOGIN = re.compile(r"(://)[^/\s:@]{0,80}:[^/\s@]{1,200}@")
_LONG = re.compile(r"[A-Za-z0-9_\-+=]{40,}")


def printable(text: str) -> str:
    """A model's answer for the terminal: line breaks stay, escape sequences and hidden characters go."""
    return _HIDDEN.sub("", _ANSI.sub("", text)).encode(errors="replace").decode().strip()


def _mask_long(match: re.Match) -> str:
    text = match.group()
    mixed = any(c.isdigit() for c in text) and any(c.isalpha() for c in text)
    return MASK if mixed else text


def clean(text: str, limit: int = 240) -> str:
    text = _HIDDEN.sub("", _ANSI.sub("", str(text)[:4000]).replace("\n", " ").replace("\t", " "))
    text = _COMMAND.sub(rf"\1{MASK}", text)
    text = _AUTH.sub(rf"\1 {MASK}", text)
    text = _URL_LOGIN.sub(rf"\1{MASK}@", text)
    text = _ALWAYS.sub(rf"\1{MASK}", text)
    text = _UNLESS_NUMBER.sub(lambda m: m.group() if m.group(2).isdigit() else m.group(1) + MASK, text)
    text = _LONG.sub(_mask_long, text).strip()
    return text if len(text) <= limit else text[:limit - 1] + "…"
