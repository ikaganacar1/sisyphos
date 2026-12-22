"""Fixed commands and files, the doctor's only way to the system. No shell, no command text from outside."""

import subprocess
from pathlib import Path

ENV = {"PATH": "/usr/bin:/usr/sbin:/bin:/sbin", "LC_ALL": "C.UTF-8", "SYSTEMD_PAGER": "", "SYSTEMD_COLORS": "0"}


class Unreadable(Exception):
    """A source could not be read. The message is short Turkish and goes to the report's `unknown` list."""


class TimedOut(Unreadable):
    """The command did not end in time, which for some questions is an answer."""


def run(*argv: str, timeout: float = 10.0, ok: tuple[int, ...] = (0,)) -> str:
    try:
        done = subprocess.run(argv, capture_output=True, timeout=timeout, env=ENV, stdin=subprocess.DEVNULL)
    except OSError as exc:
        raise Unreadable(f"{argv[0]} çalıştırılamadı") from exc
    except subprocess.TimeoutExpired as exc:
        raise TimedOut(f"{argv[0]} {timeout:.0f} sn içinde bitmedi") from exc
    if done.returncode not in ok:
        raise Unreadable(f"{argv[0]} hata verdi (kod {done.returncode})")
    return done.stdout.decode(errors="replace")


def read(path: str | Path) -> str:
    try:
        return Path(path).read_text(errors="replace")
    except OSError as exc:
        raise Unreadable(f"{path} okunamadı") from exc
