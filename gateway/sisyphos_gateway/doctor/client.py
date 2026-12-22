"""Ask the doctor over its unix socket. Used by the terminal command now, by the panel and the gateway later."""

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
