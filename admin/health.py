"""The server doctor's report for the "Sağlık" page.

The panel has no login, so it asks the doctor for its report and for nothing else: calling the doctor's tools or asking it
questions stays in the terminal. The report holds no log text.
"""

import asyncio
import json
import os

SOCKET = os.getenv("SISYPHOS_DOCTOR_SOCKET", "/run/sisyphos-doctor/doctor.sock")
TIMEOUT = 35.0  # the doctor's own process is stopped after 30 s
MAX_ANSWER = 1024 * 1024
# The doctor's own words (gateway/sisyphos_gateway/doctor/report.py; a test compares the two).
CHECK_NAMES = {"machine": "genel durum", "disks": "diskler", "disk_health": "disk sağlığı", "memory": "bellek",
               "pressure": "yoğunluk", "processes": "süreçler", "failed_units": "servisler",
               "own_units": "Sisyphos servisleri", "panel": "panel", "restarts": "yeniden başlamalar",
               "links": "ağ kartları", "network_manager": "ağ yöneticisi", "routing": "ağ yolu", "names": "ad çözme",
               "driver_errors": "ağ sürücüleri", "gpus": "ekran kartları", "gpu_slots": "takılı ekran kartları", "models": "modeller",
               "containers": "konteynerler", "updates": "güncellemeler", "clock": "saat", "backup": "yedek", "oom_kills": "bellek taşması",
               "disk_errors": "disk hataları", "gpu_errors": "ekran kartı hataları", "gate": "dış kapı"}


class DoctorUnavailable(Exception):
    """The message is Turkish and is shown on the page."""


async def _answer():
    writer = None
    try:
        async with asyncio.timeout(TIMEOUT):
            reader, writer = await asyncio.open_unix_connection(SOCKET, limit=MAX_ANSWER)
            writer.write(b'{"op": "report"}\n')
            await writer.drain()
            # Until the line ends, not until the connection does: a reader stuck on a dead disk keeps that open.
            return await reader.readuntil(b"\n")
    except PermissionError as exc:
        raise DoctorUnavailable("Panelin doktora erişim izni yok.") from exc
    except TimeoutError as exc:
        raise DoctorUnavailable("Doktor zamanında cevap vermedi.") from exc
    except asyncio.LimitOverrunError as exc:
        raise DoctorUnavailable("Doktorun cevabı çok uzun.") from exc
    except asyncio.IncompleteReadError as exc:
        raise DoctorUnavailable("Doktorun cevabı yarım kaldı.") from exc
    except OSError as exc:
        raise DoctorUnavailable("Doktor servisi çalışmıyor.") from exc
    finally:
        if writer is not None:
            writer.close()


async def measure():
    """The report as the page shows it. Anything that is not a whole report is an error, never an empty report."""
    line = await _answer()
    try:
        report = json.loads(line)
        findings, unknown = report["findings"], report["unknown"]
        if not isinstance(findings, list) or not isinstance(unknown, list):
            raise TypeError
        return {"at": report["at"], "findings": findings, "numbers": report["numbers"],
                "services": report.get("services") or {},
                "unknown": [{"name": CHECK_NAMES.get(row["check"], row["check"]), "reason": row["reason"]}
                            for row in unknown]}
    except (ValueError, KeyError, TypeError, RecursionError) as exc:
        raise DoctorUnavailable("Doktorun cevabı anlaşılamadı.") from exc


class Reports:
    """One measurement at a time: whoever asks while one is running gets that one."""

    def __init__(self):
        self.running = None

    async def get(self):
        if self.running is None or self.running.done():
            self.running = asyncio.create_task(measure())
            # When every page that waited is gone, nobody else would look at a failure.
            self.running.add_done_callback(lambda task: task.cancelled() or task.exception())
        return await asyncio.shield(self.running)

    def stop(self):
        if self.running is not None:
            self.running.cancel()
