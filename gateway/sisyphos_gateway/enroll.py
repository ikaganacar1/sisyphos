"""Enrollment (spec §4.2, P1b D3, D5): the one-shot HTTPS listener, its unprivileged worker, and a client.

`python -m sisyphos_gateway.enroll worker` is started by `sisyphos-pair add` as the `sisyphos` user.
`python -m sisyphos_gateway.enroll client --out DIR < payload.json` does what the phone does.
"""

import argparse
import errno
import hmac
import http.client
import json
import os
import select
import socket
import ssl
import sys
import tempfile
import threading
import time
from collections.abc import Callable
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

from . import pki
from .store import Store

MAX_BODY_BYTES = 16 * 1024
MAX_BAD_TOKENS = 5
SOCKET_TIMEOUT_SECONDS = 10.0
CLIENT_TIMEOUT_SECONDS = 130.0  # the owner answers in the terminal while the request waits
MAX_MESSAGE_BYTES = 1_000_000
MAX_RESPONSE_BYTES = 64 * 1024
REQUEST_BUDGET_SECONDS = 10.0  # one connection may take this long to deliver its request


def parse_address(value: str) -> tuple[str, int]:
    host, _, port = value.rpartition(":")
    return host, int(port)


def server_context(chain_file: Path, key_file: Path) -> ssl.SSLContext:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    context.load_cert_chain(chain_file, key_file)
    return context


class Channel:
    """JSON lines over pipe file descriptors, with timeouts and no hidden buffering."""

    def __init__(self, reader: int, writer: int):
        self._reader = reader
        self._writer = writer
        self._buffer = b""
        os.set_blocking(writer, False)

    def write(self, message: dict, timeout: float = 10.0) -> None:
        """Write one message within `timeout` seconds or raise TimeoutError (a peer that never reads)."""
        data = (json.dumps(message) + "\n").encode()
        deadline = time.monotonic() + timeout
        while data:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([], [self._writer], [], remaining)[1]:
                raise TimeoutError("the other side does not read")
            try:
                data = data[os.write(self._writer, data):]
            except BlockingIOError:
                continue

    def read(self, timeout: float) -> dict | None:
        """The next message, or None on timeout or when the other side closed.

        Raises ValueError on a malformed message (json.JSONDecodeError is a ValueError) or an oversized one.
        """
        deadline = time.monotonic() + max(0.0, timeout)
        while b"\n" not in self._buffer:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([self._reader], [], [], remaining)[0]:
                return None
            chunk = os.read(self._reader, 65536)
            if not chunk:
                return None
            self._buffer += chunk
            if len(self._buffer) > MAX_MESSAGE_BYTES:
                raise ValueError("message too large")
        line, _, self._buffer = self._buffer.partition(b"\n")
        try:
            return json.loads(line)
        except RecursionError:
            raise ValueError("message too deeply nested") from None


class _Listener(HTTPServer):
    def __init__(self, bind: tuple[str, int], context: ssl.SSLContext, enroll: "EnrollServer",
                 request_budget_s: float):
        self.context = context
        self.enroll = enroll
        self.request_budget_s = request_budget_s
        self._guards: dict = {}  # wrapped socket -> (timer, guard socket)
        super().__init__(bind, _Handler)

    def get_request(self):
        sock, address = self.socket.accept()
        budget = max(0.1, min(self.request_budget_s, self.enroll.remaining()))
        guard = sock.dup()

        def cut() -> None:  # a total budget per connection: socket timeouts alone restart on every dribbled byte
            try:
                guard.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

        timer = threading.Timer(budget, cut)
        timer.daemon = True
        timer.start()
        try:
            sock.settimeout(budget)
            wrapped = self.context.wrap_socket(sock, server_side=True)
        except BaseException:
            timer.cancel()
            guard.close()
            sock.close()
            raise
        self._guards[wrapped] = (timer, guard)
        return wrapped, address

    def disarm(self, request) -> None:
        """The request is read: from here on the owner's answer may take as long as the window allows."""
        entry = self._guards.get(request)
        if entry:
            entry[0].cancel()

    def shutdown_request(self, request):
        entry = self._guards.pop(request, None)
        if entry:
            entry[0].cancel()
            entry[1].close()
        super().shutdown_request(request)

    def handle_error(self, request, client_address):  # a dropped or broken client is not the owner's problem
        pass


class _Handler(BaseHTTPRequestHandler):
    server_version = "sisyphos-enroll"
    sys_version = ""

    def log_message(self, format, *args):  # never echo requests: they carry the token
        pass

    def do_GET(self):
        if self.path != "/ca":
            return self._reply(404, {"error": "not_found"})
        body = self.server.enroll.ca_pem
        self.send_response(200)
        self.send_header("Content-Type", "application/x-pem-file")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path != "/enroll":
            return self._reply(404, {"error": "not_found"})
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = -1
        if not 0 < length <= MAX_BODY_BYTES:
            return self._reply(413, {"error": "too_large"})
        try:
            body = json.loads(self.rfile.read(length))
            token, csr = body["token"], body["csr"]
            if not isinstance(token, str) or not isinstance(csr, str):
                raise TypeError
        except (ValueError, KeyError, TypeError):
            return self._reply(400, {"error": "bad_request"})
        self.server.disarm(self.request)
        status, payload = self.server.enroll.handle(token, csr)
        self._reply(status, payload)
        if status == 200:
            self.server.enroll.delivered = True  # written to the socket; whether the phone read it is unknowable

    def _reply(self, status: int, payload: dict) -> None:
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)


class EnrollServer:
    """Answers one enrollment within `window_s` (spec §4.2 steps 3-5), then stops."""

    def __init__(self, bind: tuple[str, int], context: ssl.SSLContext, token: str,
                 approve: Callable[[x509.CertificateSigningRequest], bytes | None], *, ca_pem: bytes,
                 window_s: float = 120.0, request_budget_s: float = REQUEST_BUDGET_SECONDS,
                 clock: Callable[[], float] = time.monotonic):
        self.ca_pem = ca_pem
        self._token = token.encode()
        self._approve = approve
        self._clock = clock
        self._deadline = clock() + window_s
        self._bad_tokens = 0
        self.closed = False
        self.delivered = False  # best effort: the 200 reply was written to the socket
        self.result: bytes | None = None
        self._listener = _Listener(bind, context, self, request_budget_s)

    @property
    def address(self) -> tuple[str, int]:
        host, port = self._listener.server_address[:2]
        return host, port

    def remaining(self) -> float:
        return self._deadline - self._clock()

    def handle(self, token: str, csr_pem: str) -> tuple[int, dict]:
        if self.closed or self.remaining() <= 0:
            return 410, {"error": "closed"}
        if not hmac.compare_digest(token.encode(), self._token):
            self._bad_tokens += 1
            if self._bad_tokens >= MAX_BAD_TOKENS:
                self.closed = True
            return 403, {"error": "bad_token"}
        try:
            csr = pki.validate_csr(csr_pem.encode())
        except pki.PkiError as exc:
            return 400, {"error": "bad_csr", "message": str(exc)}
        self.closed = True  # the token is spent, whatever the owner answers
        chain = self._approve(csr)
        if chain is None:
            return 403, {"error": "rejected"}
        self.result = chain
        return 200, {"chain": chain.decode()}

    def serve(self) -> bytes | None:
        """Serve until a device is enrolled, the token is spent or the window ends. Returns the chain or None."""
        try:
            while not self.closed and self.remaining() > 0:
                self._listener.timeout = max(0.05, min(1.0, self.remaining()))
                self._listener.handle_request()
        finally:
            self._listener.server_close()
        return self.result


def worker(channel: Channel) -> int:
    """The unprivileged half of `sisyphos-pair add`: TLS, HTTP and the database, never the CA key (D3)."""
    settings = channel.read(10)
    if settings is None:
        return 2
    name = settings["name"]
    store = Store(Path(settings["db"]))
    try:
        if any(device["name"] == name and not device["revoked_at"] for device in store.list_devices()):
            channel.write({"type": "error", "code": "name_active"})
            return 1
        with tempfile.TemporaryDirectory() as folder:  # 0700; the context keeps the key after the files go
            chain_file, key_file = Path(folder) / "chain.pem", Path(folder) / "key.pem"
            chain_file.write_text(settings["chain"])
            pki.write_private(key_file, settings["key"].encode())
            context = server_context(chain_file, key_file)

        def approve(csr: x509.CertificateSigningRequest) -> bytes | None:
            channel.write({"type": "csr", "csr": csr.public_bytes(serialization.Encoding.PEM).decode()})
            answer = channel.read(server.remaining())
            if not isinstance(answer, dict) or answer.get("type") != "chain":
                return None
            if not isinstance(answer.get("chain"), str):
                return None
            chain = answer["chain"].encode()
            try:
                device = x509.load_pem_x509_certificates(chain)[0]
            except (ValueError, IndexError):
                return None
            try:
                store.add_device(name, pki.sha256_hex(device), format(device.serial_number, "x"))
            except Exception:  # the owner learns only a code; the phone only gets a refusal
                channel.write({"type": "error", "code": "store_failed"})
                return None
            return chain

        try:
            server = EnrollServer(parse_address(settings["bind"]), context, settings["token"], approve,
                                  ca_pem=settings["ca"].encode(), window_s=float(settings["window"]))
        except OSError as error:
            if error.errno != errno.EADDRINUSE:
                raise
            channel.write({"type": "error", "code": "port_busy"})
            return 1
        host, port = server.address
        channel.write({"type": "ready", "address": f"{host}:{port}"})
        enrolled = server.serve() is not None
        channel.write({"type": "done", "enrolled": enrolled, "delivered": server.delivered})
        return 0
    finally:
        store.close()


def _https(context: ssl.SSLContext, address: tuple[str, int], method: str, path: str,
           body: str | None = None, timeout: float = CLIENT_TIMEOUT_SECONDS) -> tuple[int, bytes]:
    connection = http.client.HTTPSConnection(address[0], address[1], context=context, timeout=timeout)
    try:
        headers = {"Content-Type": "application/json"} if body is not None else {}
        connection.request(method, path, body=body, headers=headers)
        response = connection.getresponse()
        data = response.read(MAX_RESPONSE_BYTES + 1)
        if len(data) > MAX_RESPONSE_BYTES:
            raise pki.PkiError("The enrollment response is too large.")
        return response.status, data
    finally:
        connection.close()


def fetch_ca(address: tuple[str, int], ca_sha256: str) -> x509.Certificate:
    """Read the CA over an unverified channel and accept it only if it matches the QR code's pin."""
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    status, body = _https(context, address, "GET", "/ca", timeout=SOCKET_TIMEOUT_SECONDS)
    if status != 200:
        raise pki.PkiError(f"GET /ca answered {status}.")
    ca = x509.load_pem_x509_certificate(body)
    if not hmac.compare_digest(pki.sha256_hex(ca), ca_sha256):
        raise pki.PkiError("The enrollment server's CA does not match the QR code.")
    return ca


def enroll(payload: dict, key: ec.EllipticCurvePrivateKey) -> list[x509.Certificate]:
    """Spec §4.2 step 3 from the phone's side: pin the CA, then send a CSR over a verified channel."""
    address = parse_address(payload["enroll"])
    ca = fetch_ca(address, payload["ca_sha256"])
    context = ssl.create_default_context(cadata=pki.pem(ca).decode())  # checks the server's IP SAN too
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    csr = (x509.CertificateSigningRequestBuilder()
           .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, payload["name"])]))
           .sign(key, hashes.SHA256()))
    body = json.dumps({"token": payload["token"], "csr": csr.public_bytes(serialization.Encoding.PEM).decode()})
    status, raw = _https(context, address, "POST", "/enroll", body)
    if status != 200:
        raise pki.PkiError(f"Enrollment failed: {status} {raw.decode(errors='replace')}")
    try:
        chain = x509.load_pem_x509_certificates(json.loads(raw)["chain"].encode())
    except (ValueError, KeyError, TypeError) as exc:
        raise pki.PkiError("The enrollment response is not a certificate chain.") from exc
    _check_chain(chain, ca, key, payload["ca_sha256"])
    return chain


def _check_chain(chain: list[x509.Certificate], ca: x509.Certificate, key, ca_sha256: str) -> None:
    """The phone trusts nothing it is handed: device certificate plus pinned CA, for this key, for client use."""
    if len(chain) != 2:
        raise pki.PkiError("The returned chain must hold exactly a device certificate and the CA.")
    if not hmac.compare_digest(pki.sha256_hex(chain[-1]), ca_sha256):
        raise pki.PkiError("The returned chain does not end in the pinned CA.")
    device = chain[0]
    try:
        device.verify_directly_issued_by(ca)
        usage = device.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value
    except (InvalidSignature, ValueError, TypeError, x509.ExtensionNotFound) as exc:
        raise pki.PkiError("The device certificate is not issued by the pinned CA.") from exc
    if device.public_key().public_bytes(*pki.SPKI) != key.public_key().public_bytes(*pki.SPKI):
        raise pki.PkiError("The device certificate is for a different key.")
    if ExtendedKeyUsageOID.CLIENT_AUTH not in usage:
        raise pki.PkiError("The device certificate is not valid for client authentication.")


def main(argv: list[str] | None = None, stdin=None) -> int:
    parser = argparse.ArgumentParser(description="Sisyphos eşleştirme: dinleyici işçisi ve test istemcisi.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("worker", help="sisyphos-pair'in başlattığı yetkisiz dinleyici")
    client = commands.add_parser("client", help="telefonun yaptığını yapar; QR içeriğini stdin'den okur")
    client.add_argument("--out", required=True, type=Path, help="anahtar ve sertifikanın yazılacağı yeni dizin")
    args = parser.parse_args(argv)
    if args.command == "worker":
        return worker(Channel(sys.stdin.fileno(), sys.stdout.fileno()))
    payload = json.loads((stdin or sys.stdin).read())
    key = ec.generate_private_key(ec.SECP256R1())
    chain = enroll(payload, key)
    args.out.mkdir(mode=0o700, parents=True)
    pki.write_private(args.out / "device.key", pki.key_pem(key))
    (args.out / "device.crt").write_bytes(b"".join(pki.pem(cert) for cert in chain[:-1]))
    (args.out / "ca.crt").write_bytes(pki.pem(chain[-1]))
    print(f"Sertifika yazıldı: {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
