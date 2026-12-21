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
import time
from pathlib import Path

import segno
from cryptography.hazmat.primitives import serialization

from . import pki
from .enroll import Channel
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
    stream = stream or sys.stdin
    print(prompt, end=" ", flush=True)
    if timeout <= 0 or not select.select([stream], [], [], timeout)[0]:
        print("\nSüre doldu.")
        return False
    return stream.readline().strip().lower() in ("e", "evet")


def show_qr(payload: dict, with_json: bool = False) -> None:
    text = json.dumps(payload, separators=(",", ":"))
    segno.make(text, error="m").terminal(compact=True)
    if with_json:
        print("QR içeriği (yalnız test için, kimseyle paylaşmayın):", text)
    print(f"{int(WINDOW_SECONDS)} sn içinde telefonla, ev Wi-Fi'sinden okutun.")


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


def run_add(*, name: str, ca_key, ca_cert, enroll_ip: str, db: Path, public: str, lan: str,
            port: int = ENROLL_PORT, window: float = WINDOW_SECONDS, worker_user: str | None = None,
            announce=show_qr, approve_prompt=ask) -> bool:
    if not pki.NAME_PATTERN.match(name):
        raise SystemExit("Geçersiz cihaz adı: küçük harf, rakam ve '-', en fazla 32 karakter.")
    deadline = time.monotonic() + window
    enroll_key, enroll_cert = pki.issue_enroll_cert(ca_key, ca_cert, enroll_ip)
    token = secrets.token_urlsafe(32)
    identity = {"user": worker_user, "group": worker_user, "extra_groups": []} if worker_user else {}
    # -I, cwd="/" and a minimal environment: the caller's directory, PYTHON* and OPENSSL_* variables never reach the
    # worker's imports or its TLS library.
    child = subprocess.Popen([sys.executable, "-I", "-m", "sisyphos_gateway.enroll", "worker"], cwd="/",
                             env={"PATH": os.defpath, "LC_ALL": "C.UTF-8"}, stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, bufsize=0, close_fds=True, **identity)
    channel = Channel(child.stdout.fileno(), child.stdin.fileno())
    try:
        channel.write({"name": name, "db": str(db), "bind": f"{enroll_ip}:{port}", "token": token,
                       "chain": (pki.pem(enroll_cert) + pki.pem(ca_cert)).decode(),
                       "key": pki.key_pem(enroll_key).decode(), "ca": pki.pem(ca_cert).decode(), "window": window})
        first = channel.read(min(10.0, deadline - time.monotonic()))
        if not first or first.get("type") != "ready":
            print((first or {}).get("message", "Eşleştirme dinleyicisi başlamadı."), file=sys.stderr)
            return False
        announce({"v": 1, "name": name, "public": public, "lan": lan, "enroll": first["address"], "token": token,
                  "ca_sha256": pki.sha256_hex(ca_cert)})
        while True:
            message = channel.read(deadline - time.monotonic())
            if message is None:
                print("Süre doldu ya da dinleyici kapandı.", file=sys.stderr)
                return False
            kind = message.get("type")
            if kind == "done":
                return bool(message.get("enrolled"))
            if kind == "error":
                print(message.get("message", "Dinleyici hatası."), file=sys.stderr)
            elif kind == "csr":
                channel.write(answer_csr(message, name=name, ca_key=ca_key, ca_cert=ca_cert, deadline=deadline,
                                         approve_prompt=approve_prompt))
    finally:
        if child.poll() is None:
            child.kill()
        child.wait()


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
