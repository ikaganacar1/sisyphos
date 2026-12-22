"""Ask the doctor over its unix socket: request() for the terminal command, ask() for the gateway."""

import asyncio
import json
import socket

SOCKET = "/run/sisyphos-doctor/doctor.sock"
TIMEOUT = 35.0  # the service itself is stopped after 30 s
MAX_ANSWER = 1024 * 1024


class DoctorUnavailable(Exception):
    """Message is Turkish and may be shown."""


def request(body: dict, path: str = SOCKET, timeout: float = TIMEOUT) -> dict:
    answer = bytearray()
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
            connection.settimeout(timeout)
            connection.connect(path)
            connection.sendall(json.dumps(body).encode() + b"\n")
            # Until the line ends, not until the connection does: a reader stuck on a dead disk keeps that open.
            while not answer.endswith(b"\n") and (chunk := connection.recv(65536)):
                answer += chunk
                if len(answer) > MAX_ANSWER:
                    raise DoctorUnavailable("Doktorun cevabı çok uzun.")
    except PermissionError as exc:
        raise DoctorUnavailable("Doktora erişim iznin yok; komutu sunucunun sahibi olan kullanıcıyla çalıştır.") from exc
    except TimeoutError as exc:
        raise DoctorUnavailable("Doktor zamanında cevap vermedi.") from exc
    except OSError as exc:
        raise DoctorUnavailable("Doktor servisi çalışmıyor.") from exc
    return _decoded(answer)


def _decoded(answer: bytes) -> dict:
    try:
        value = json.loads(answer)
    except ValueError as exc:
        raise DoctorUnavailable("Doktorun cevabı yarım kaldı.") from exc
    if not isinstance(value, dict):
        raise DoctorUnavailable("Doktorun cevabı anlaşılamadı.")
    return value


def report(path: str = SOCKET) -> dict:
    value = request({"op": "report"}, path)
    if "findings" not in value:
        raise DoctorUnavailable("Doktor rapor veremedi.")
    return value


def tool(name: str, arguments: dict, path: str = SOCKET) -> dict:
    return request({"op": "tool", "name": name, "arguments": arguments}, path)


async def ask(body: dict, path: str = SOCKET, timeout: float = TIMEOUT) -> dict:
    """request() for an event loop: others go on while the doctor measures, and a cancelled run lets go at once."""
    writer = None
    try:
        async with asyncio.timeout(timeout):
            reader, writer = await asyncio.open_unix_connection(path, limit=MAX_ANSWER)
            writer.write(json.dumps(body).encode() + b"\n")
            await writer.drain()
            answer = await reader.readuntil(b"\n")
    except PermissionError as exc:
        raise DoctorUnavailable("Gateway'in doktora erişim izni yok.") from exc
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
    return _decoded(answer)


async def ask_report(path: str = SOCKET) -> dict:
    value = await ask({"op": "report"}, path)
    if "findings" not in value:
        raise DoctorUnavailable("Doktor rapor veremedi.")
    return value
