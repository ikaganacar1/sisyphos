"""sisyphos-pair: create the CA, pair, list and revoke devices (spec §4). Run with sudo on the server.

`add` is split in two (P1b D3): this root process holds the CA key and never touches the network or the
database; the listener runs as `sisyphos` in a separately exec'd worker (`enroll.worker`).
"""

import argparse
import hashlib
import ipaddress
import json
import os
import pwd
import resource
import secrets
import select
import subprocess
import sys
import termios
import time
from pathlib import Path

import segno
from cryptography.hazmat.primitives import serialization

from . import pki
from .enroll import Channel, parse_address
from .store import Store

DEFAULT_PKI = Path("/etc/sisyphos/pki")
DEFAULT_STATE = Path("/var/lib/sisyphos-gateway")
DEFAULT_HOST_ENV = Path("/etc/sisyphos/host.env")
SERVICE_USER = "sisyphos"
API_PORT = 25565
ENROLL_PORT = 25567
WINDOW_SECONDS = 120.0
ADDRESS_KEYS = ("PUBLIC_IP", "LAN_IP")


def read_host_env(path: Path) -> dict[str, str]:
    """KEY=VALUE lines as data, never as shell. The addresses must be IP addresses."""
    values = {}
    for line in path.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip().strip('"')
    for key in ADDRESS_KEYS:
        if key in values:
            try:
                ipaddress.ip_address(values[key])
            except ValueError:
                raise SystemExit(f"{path}: {key} bir IP adresi değil.") from None
    return values


def drop_privileges(user: str = SERVICE_USER) -> None:
    """Become the gateway's user before opening its database."""
    if os.geteuid() != 0:
        return
    entry = pwd.getpwnam(user)
    os.setgroups([])
    os.setgid(entry.pw_gid)
    os.setuid(entry.pw_uid)
    if os.geteuid() != entry.pw_uid or os.getuid() != entry.pw_uid or os.getgid() != entry.pw_gid:
        raise SystemExit("Root yetkisi bırakılamadı.")


def ask(prompt: str, timeout: float, stream=None) -> bool:
    """A yes/no question with a hard deadline: no type-ahead, at most 64 bytes, never blocks past `timeout`."""
    stream = stream or sys.stdin
    descriptor = stream.fileno()
    if os.isatty(descriptor):
        termios.tcflush(descriptor, termios.TCIFLUSH)  # keys typed before the prompt are not an answer
    print(prompt, end=" ", flush=True)
    deadline = time.monotonic() + timeout
    data = b""
    while b"\n" not in data and len(data) < 64:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([descriptor], [], [], remaining)[0]:
            print("\nSüre doldu.")
            return False
        chunk = os.read(descriptor, 64 - len(data))
        if not chunk:
            break
        data += chunk
    answer = data.partition(b"\n")[0].decode(errors="replace").strip().lower()
    return answer in ("e", "evet")


def show_qr(payload: dict, with_json: bool = False) -> None:
    text = json.dumps(payload, separators=(",", ":"))
    segno.make(text, error="m").terminal(compact=True)
    sys.stdout.flush()  # a piped stdout is block-buffered: the owner must see the QR before the window runs
    if with_json:
        print("QR içeriği (yalnız test için, kimseyle paylaşmayın):", text, flush=True)
    print(f"{int(WINDOW_SECONDS)} sn içinde telefonla, ev Wi-Fi'sinden okutun.", flush=True)


def key_summary(csr) -> str:
    der = csr.public_key().public_bytes(serialization.Encoding.DER,
                                        serialization.PublicFormat.SubjectPublicKeyInfo)
    digest = hashlib.sha256(der).hexdigest()
    return ":".join(digest[i:i + 4] for i in range(0, 16, 4))


def answer_csr(message: dict, *, name: str, ca_key, ca_cert, deadline: float, approve_prompt) -> dict:
    """The parent's reply to a forwarded CSR: check it again, ask the owner, re-check the time, sign."""
    try:
        csr = pki.validate_csr(str(message.get("csr", "")).encode())  # never trust the worker's check
    except pki.PkiError:
        return {"type": "reject"}
    question = f"{name} · anahtar özeti {key_summary(csr)} · onaylıyor musun? [e/H]"
    if not approve_prompt(question, deadline - time.monotonic()) or time.monotonic() >= deadline:
        return {"type": "reject"}
    cert = pki.issue_device_cert(ca_key, ca_cert, name, csr)
    return {"type": "chain", "chain": (pki.pem(cert) + pki.pem(ca_cert)).decode()}


WORKER_ERRORS = {
    "name_active": "'{name}' adında etkin bir cihaz var. Önce iptal edin: sisyphos-pair revoke {name}",
    "store_failed": "Cihaz veritabanına kaydedilemedi.",
    "port_busy": f"Eşleştirme portu ({ENROLL_PORT}) meşgul: başka bir eşleştirme penceresi açık olabilir.",
}
UNKNOWN_WORKER_ERROR = "Dinleyici bir hata bildirdi."
BROKEN_CHANNEL = "Dinleyiciyle iletişim bozuldu; eşleştirme durduruldu."
UNCERTAIN = ("Sertifika imzalandı ama dinleyiciden sonuç gelmedi: kayıt durumu belirsiz. `sudo sisyphos-pair list` "
             "ile bakın; gerekirse `sudo sisyphos-pair revoke {name}` ve yeniden `add`.")
NOT_DELIVERED = ("Uyarı: cihaz kaydedildi ama telefon sertifikasını almamış olabilir. Telefonda eşleşme görünmezse "
                 "önce 'sisyphos-pair revoke {name}' ile iptal edin, sonra yeniden ekleyin.")


class ProtocolViolation(Exception):
    """The worker said something the signer's state machine does not allow."""


def worker_argv() -> list[str]:
    # -I: the caller's directory and PYTHON* variables never reach the worker's imports.
    return [sys.executable, "-I", "-m", "sisyphos_gateway.enroll", "worker"]


def _kind(message) -> str:
    if not isinstance(message, dict) or not isinstance(message.get("type"), str):
        raise ProtocolViolation("message without a type")
    return message["type"]


def _worker_error_text(message: dict, name: str) -> str:
    """Only fixed text is ever printed; the worker contributes at most a known code."""
    code = message.get("code")
    template = WORKER_ERRORS.get(code) if isinstance(code, str) else None
    return template.format(name=name) if template else UNKNOWN_WORKER_ERROR


class ExchangeState:
    """What run_add's handlers need to know about how far the conversation got."""

    def __init__(self) -> None:
        self.chain_sent = False


def _listener_address(message: dict, enroll_ip: str, port: int) -> str:
    """The announced address must be the one the signer asked for: the QR sends the phone there."""
    address = message.get("address")
    if not isinstance(address, str):
        raise ProtocolViolation("bad address")
    host, announced_port = parse_address(address)
    if ipaddress.ip_address(host) != ipaddress.ip_address(enroll_ip):
        raise ProtocolViolation("unexpected listener host")
    if not 1 <= announced_port <= 65535:
        raise ProtocolViolation("bad port")
    if port != 0 and announced_port != port:
        raise ProtocolViolation("unexpected listener port")
    return address


def _warn_if_uncertain(state: ExchangeState, name: str) -> None:
    if state.chain_sent:
        print(UNCERTAIN.format(name=name), file=sys.stderr)


def _exchange(channel: Channel, *, name: str, ca_key, ca_cert, token: str, deadline: float, announce,
              approve_prompt, settings: dict, public: str, lan: str, enroll_ip: str, port: int,
              state: ExchangeState) -> bool:
    """The signer's side of the conversation. It trusts nothing the worker says."""
    channel.write(settings, timeout=max(0.1, deadline - time.monotonic()))
    first = channel.read(max(0.0, min(10.0, deadline - time.monotonic())))
    if first is None:
        print("Eşleştirme dinleyicisi başlamadı.", file=sys.stderr)
        return False
    kind = _kind(first)
    if kind == "error":
        print(_worker_error_text(first, name), file=sys.stderr)
        return False
    if kind != "ready":
        raise ProtocolViolation("expected ready")
    address = _listener_address(first, enroll_ip, port)
    announce({"v": 1, "name": name, "public": public, "lan": lan, "enroll": address,
              "token": token, "ca_sha256": pki.sha256_hex(ca_cert)})
    csr_seen = False
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            print("Süre doldu.", file=sys.stderr)
            _warn_if_uncertain(state, name)
            return False
        message = channel.read(remaining)
        if message is None:
            print("Süre doldu ya da dinleyici kapandı.", file=sys.stderr)
            _warn_if_uncertain(state, name)
            return False
        kind = _kind(message)
        if kind == "done":
            enrolled = message.get("enrolled")
            if not isinstance(enrolled, bool) or (enrolled and not state.chain_sent):
                raise ProtocolViolation("done without a signed chain")
            if enrolled and message.get("delivered") is not True:
                print(NOT_DELIVERED.format(name=name), file=sys.stderr)
            return enrolled and state.chain_sent
        if kind == "error":
            print(_worker_error_text(message, name), file=sys.stderr)
        elif kind == "csr":
            if csr_seen:
                raise ProtocolViolation("second csr")
            csr_seen = True
            reply = answer_csr(message, name=name, ca_key=ca_key, ca_cert=ca_cert, deadline=deadline,
                               approve_prompt=approve_prompt)
            channel.write(reply, timeout=max(0.1, deadline - time.monotonic()))
            state.chain_sent = reply["type"] == "chain"
        else:
            raise ProtocolViolation("unknown message type")


def run_add(*, name: str, ca_key, ca_cert, enroll_ip: str, db: Path, public: str, lan: str,
            port: int = ENROLL_PORT, window: float = WINDOW_SECONDS, worker_user: str | None = None,
            announce=show_qr, approve_prompt=ask) -> bool:
    if not pki.NAME_PATTERN.fullmatch(name):
        raise SystemExit("Geçersiz cihaz adı: küçük harf, rakam ve '-', en fazla 32 karakter.")
    deadline = time.monotonic() + window
    enroll_key, enroll_cert = pki.issue_enroll_cert(ca_key, ca_cert, enroll_ip)
    token = secrets.token_urlsafe(32)
    identity = {"user": worker_user, "group": worker_user, "extra_groups": []} if worker_user else {}
    # cwd="/", a minimal environment, no shared terminal (stderr to /dev/null, own session): the worker can neither
    # load code from the caller's directory, nor draw over the approval prompt, nor type into the terminal.
    child = subprocess.Popen(worker_argv(), cwd="/", env={"PATH": os.defpath, "LC_ALL": "C.UTF-8"},
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             bufsize=0, close_fds=True, start_new_session=True, **identity)
    settings = {"name": name, "db": str(db), "bind": f"{enroll_ip}:{port}", "token": token,
                "chain": (pki.pem(enroll_cert) + pki.pem(ca_cert)).decode(),
                "key": pki.key_pem(enroll_key).decode(), "ca": pki.pem(ca_cert).decode(), "window": window}
    state = ExchangeState()
    try:
        channel = Channel(child.stdout.fileno(), child.stdin.fileno())
        return _exchange(channel, name=name, ca_key=ca_key, ca_cert=ca_cert, token=token, deadline=deadline,
                         announce=announce, approve_prompt=approve_prompt,
                         settings=settings, public=public, lan=lan, enroll_ip=enroll_ip, port=port, state=state)
    except (ValueError, TypeError, KeyError, OSError, ProtocolViolation):
        print(BROKEN_CHANNEL, file=sys.stderr)
        _warn_if_uncertain(state, name)
        return False
    finally:
        if child.poll() is None:
            child.kill()
        child.wait()
        for pipe in (child.stdin, child.stdout):
            pipe.close()


def print_devices(devices: list[dict]) -> None:
    if not devices:
        print("Eşleştirilmiş cihaz yok.")
        return
    for device in devices:
        state = f"iptal {device['revoked_at']}" if device["revoked_at"] else "etkin"
        print(f"{device['name']:<32} {state:<36} eklendi {device['created_at']}  "
              f"son görülme {device['last_seen_at'] or '-'}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="sisyphos-pair", description="Sisyphos cihaz eşleştirme (sudo ile).")
    parser.add_argument("--pki", type=Path, default=DEFAULT_PKI)
    parser.add_argument("--state", type=Path, default=DEFAULT_STATE)
    parser.add_argument("--host-env", type=Path, default=DEFAULT_HOST_ENV)
    commands = parser.add_subparsers(dest="command", required=True)
    for command, text in (("init", "CA'yı ve sunucu sertifikasını bir kez oluşturur"),
                          ("renew-server", "CA'yı koruyarak sunucu sertifikasını yeniler")):
        sub = commands.add_parser(command, help=text)
        sub.add_argument("--public-ip")
        sub.add_argument("--lan-ip")
    add = commands.add_parser("add", help="yeni bir cihazı QR ile eşleştirir")
    add.add_argument("--name", required=True)
    add.add_argument("--show-json", action="store_true", help="QR içeriğini metin olarak da yazar (test için)")
    commands.add_parser("list", help="cihazları listeler")
    revoke = commands.add_parser("revoke", help="bir cihazı iptal eder")
    revoke.add_argument("name")
    args = parser.parse_args(argv)

    if os.geteuid() != 0:
        print("sisyphos-pair root ister: sudo sisyphos-pair ...", file=sys.stderr)
        return 1
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))  # no core file may ever hold the CA key
    env = read_host_env(args.host_env) if args.host_env.exists() else {}
    paths = pki.PkiPaths(args.pki)
    db = args.state / "gateway.sqlite"
    lan_ip = getattr(args, "lan_ip", None) or env.get("LAN_IP", "10.10.10.10")
    public_ip = getattr(args, "public_ip", None) or env.get("PUBLIC_IP")
    for value in (lan_ip, public_ip):
        if value:
            ipaddress.ip_address(value)

    if args.command in ("init", "renew-server", "add") and not public_ip:
        print("PUBLIC_IP yok: --public-ip verin ya da /etc/sisyphos/host.env'e yazın.", file=sys.stderr)
        return 1
    try:
        if args.command == "init":
            created = pki.init_pki(paths, [public_ip, lan_ip])
            print("PKI oluşturuldu." if created else "PKI zaten var ve doğrulandı; korundu.")
            if pki.server_ips(paths) != [public_ip, lan_ip]:
                print("Uyarı: sunucu sertifikasındaki adresler verilenlerden farklı. Düzeltmek için: "
                      "sudo sisyphos-pair renew-server, sonra sudo systemctl reload sisyphos-edge",
                      file=sys.stderr)
            print("CA özeti (sha256):", pki.sha256_hex(pki.load_ca(paths)[1]))
            return 0
        if args.command == "renew-server":
            pki.renew_server_cert(paths, [public_ip, lan_ip])
            print("Sunucu sertifikası yenilendi. Uygulamak için: sudo systemctl reload sisyphos-edge")
            return 0
    except pki.PkiError as exc:
        print(f"PKI hatası: {exc}", file=sys.stderr)
        return 1
    if args.command == "add":
        ca_key, ca_cert = pki.load_ca(paths)
        ok = run_add(name=args.name, ca_key=ca_key, ca_cert=ca_cert, enroll_ip=lan_ip, db=db,
                     public=f"{public_ip}:{API_PORT}", lan=f"{lan_ip}:{API_PORT}", worker_user=SERVICE_USER,
                     announce=lambda payload: show_qr(payload, with_json=args.show_json))
        print("Eşleştirildi." if ok else "Eşleştirme tamamlanmadı.")
        return 0 if ok else 1

    drop_privileges()
    store = Store(db)
    try:
        if args.command == "list":
            print_devices(store.list_devices())
            return 0
        if store.revoke_device(args.name):
            print(f"{args.name} iptal edildi. Açık bağlantısı en geç 30 sn içinde kapanır.")
            return 0
        print(f"Etkin '{args.name}' cihazı yok.", file=sys.stderr)
        return 1
    finally:
        store.close()


if __name__ == "__main__":
    raise SystemExit(main())
