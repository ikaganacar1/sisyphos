# P1b: Edge, Pairing and Deploy Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Put the P1a gateway on the internet safely. The phone reaches it only through mTLS on `:25565`, gets its certificate through a LAN-only pairing flow, and the gateway runs as a hardened system service.

**Architecture:**
- A dedicated nginx instance (`sisyphos-edge.service`, its own config) terminates TLS 1.3 on `:25565` and requires a client certificate from the Sisyphos device CA. It writes the identity headers itself and proxies to the gateway over a unix socket. Only the gateway's group can open that socket.
- `sisyphos-pair` (run with sudo) is split in two:
  - A root signer holds the CA key and never touches the network or the database.
  - An unprivileged worker, `exec`'d as `sisyphos`, runs the one-shot HTTPS enrollment listener on the LAN with a 10-minute certificate, and writes the device to the gateway database.
  - The owner approves in the terminal. The signer enforces a hard 120 s window.
- Everything up to Task 8 is built and tested without root. Tasks 9–11 are run by Kağan with sudo.

**Tech Stack:** Python 3.12, `cryptography` (CA, CSR, certificates), stdlib `http.server` + `ssl` (enrollment), `segno` (terminal QR), nginx 1.24 (system package, a separate instance), systemd 255, ufw.

**Spec:** `docs/superpowers/specs/2026-12-21-sisyphos-mobile-v1-design.md` §3, §4, §12 (Nginx and sisyphos-pair tests), §13. The `/api/v1` contract (§5) is frozen; this plan does not change it.

---

## Decisions taken in this plan

Measured on the server on 2026-12-21 (read-only):

- **System nginx:** installed and **disabled**. Its `sites-enabled` holds two old sites, `default` on `:80` and `reid_pipeline` on `:3000`.
- **`ufw`:** `ENABLED=yes`. `:25565` is reachable today only because Docker publishes `dede-konak` there; Docker bypasses ufw.
- **`dede-konak`:** restart policy `unless-stopped`.
- **Interfaces:** `enp11s0` is `10.10.10.10/24`.
- **uvicorn:** `chmod`s a unix socket to `0666` after binding (`uvicorn/config.py:578`).

| # | Decision | Why |
|---|---|---|
| D1 | **A separate nginx instance**, `sisyphos-edge.service` with `/etc/sisyphos/edge/nginx.conf`. The system `nginx.service` stays disabled and untouched. | Enabling the system nginx would also bring up the two old sites on `:80` and `:3000`. A separate instance changes nothing else on the host and rolls back cleanly. |
| D2 | **nginx → gateway over a unix socket**, `/run/sisyphos-gateway/gateway.sock`. Its directory is `0750 sisyphos:sisyphos`, and nginx workers run as `user www-data sisyphos;`. The gateway stops listening on `127.0.0.1:11450` in production; dev keeps TCP. | This closes the P1a follow-up: any local process, or a Docker container on the host network, could reach `127.0.0.1:11450` and forge `X-Client-Cert`. The directory permission is what protects the socket, because uvicorn makes the socket itself `0666`. |
| D3 | **Signer and listener are separate processes.** The root `sisyphos-pair add` holds the CA key, sets `RLIMIT_CORE=0`, and never parses network input or opens the database. It issues a 10-minute enrollment certificate and `exec`s `python -m sisyphos_gateway.enroll worker` as `sisyphos` (`Popen(user=, group=, extra_groups=[])`); the two talk in JSON lines over pipes. The worker does TLS, HTTP and the database write, and holds neither the CA key nor the nginx key. The signer validates every forwarded CSR again, asks the owner, re-checks the deadline before signing, and kills the worker at the deadline. | A bug in the HTTP or TLS path cannot reach the CA key, and the gateway's user cannot ptrace a root process. The database is written by its owner, so no root-owned SQLite journal is left behind. A silent client cannot stretch the window, because the signer's deadline is absolute (Astra, P1b plan review 1 and 3). |
| D4 | **Installed snapshot:** a release venv under `/opt/sisyphos-gateway/releases/<sha>`, reached through `/opt/sisyphos-gateway/current` (D10). It is built from `gateway/requirements.lock` (the tested versions) plus the package itself without dependencies. `capabilities.yaml` is copied to `/etc/sisyphos/`. Upgrading means running the install script again. | The service does not run from the working tree, so a half-edited checkout cannot break production. |
| D5 | **Both TLS endpoints present a full chain ending in the device CA.** nginx uses `server.crt + device-ca.crt`; the enrollment listener uses its 10-minute certificate plus the CA. The listener also serves `GET /ca`. The client accepts the CA only if `sha256(DER) == ca_sha256` from the QR code, then verifies the server certificate and its IP SAN normally. | The phone has no CA before pairing. The QR pin makes the first, unverified read safe. |
| D6 | **Body limits:** `client_max_body_size 21m` on `/api/v1/uploads`, `1m` everywhere else. | The gateway's upload limit is 20 MiB plus multipart overhead. The P1a follow-up named about 21 MB; the spec's 25 m was looser than needed. |
| D7 | **Root steps** (Tasks 9–11) are typed by Kağan in the Terminal panel. Claude prepares each command and verifies the result read-only. No agent ever uses sudo. | This is the user's standing rule. |
| D8 | **QR code:** `segno`, pure Python with no dependencies. `--show-json` also prints the QR's JSON, for the live test. The test client reads it from **stdin**, so the token is never a process argument or in shell history. | `qrencode` is not installed, and the live test needs the payload as text (Astra review 6). |
| D9 | **The PKI is created once, atomically.** It is built in a 0700 staging directory next to the target, fully verified (keys match certificates, chain, modes) and renamed into place. A valid existing PKI is kept; a broken one stops with its reason and is never replaced automatically. `sisyphos-pair renew-server` issues a new server certificate for new addresses and keeps the CA. | A half-written PKI must not look complete to the next install. Replacing the CA would unpair every device (Astra review 4). |
| D10 | **Releases:** the install script installs only the committed tree (`git archive HEAD`). It refuses uncommitted changes in `gateway/` or `deploy/`. Each commit gets its own venv under `/opt/sisyphos-gateway/releases/<sha>`, built from the lock with `--no-build-isolation` (`setuptools` is pinned), and checked with `pip check` and an import. Then `current` is switched atomically. `host.env` is read as data; only two validated IP addresses are taken. | Root never executes a configuration file. A failed upgrade leaves the running release alone, and rolling back is one symlink (Astra review 2 and 10). |
| D11 | **Connection limits:** `/api/v1/events` has its own `limit_req` (1 r/s, burst 10) and `limit_conn` 8 per IP. `worker_connections` is 1024. `client_header_timeout 10s` also bounds the TLS handshake, because nginx 1.24 has no `ssl_handshake_timeout`. | Each proxied WebSocket costs two connections, and one client should not be able to exhaust them (Astra review 5). |

## File structure

| Path | Responsibility |
|---|---|
| `gateway/sisyphos_gateway/main.py` | Modify. Choose a unix socket (`SISYPHOS_UDS`) or loopback TCP. |
| `gateway/sisyphos_gateway/config.py` | Modify. Read the `SISYPHOS_CAPABILITIES` path. |
| `gateway/sisyphos_gateway/pki.py` | Create. The CA, server and device certificates, CSR validation, key files. |
| `gateway/sisyphos_gateway/enroll.py` | Create. The one-shot HTTPS enrollment listener, its unprivileged worker, the pipe channel, and the client (used by tests and the live smoke test). |
| `gateway/sisyphos_gateway/pair.py` | Create. The `sisyphos-pair` CLI and root signer: `init`, `renew-server`, `add`, `list`, `revoke`. |
| `gateway/sisyphos_gateway/edge.py` | Create. Render the nginx template, with a CLI for the install script. |
| `deploy/edge/nginx.conf.template` | Create. The edge configuration. |
| `deploy/systemd/sisyphos-gateway.service`, `deploy/systemd/sisyphos-edge.service` | Create. The service units. |
| `deploy/install-gateway.sh` | Create. Root: user, directories, a release venv from the committed tree, PKI, edge config, units. Leaves ufw, Docker and `:25565` alone. |
| `deploy/host.env.example` | Create. `PUBLIC_IP` and `LAN_IP`. The real `deploy/host.env` is git-ignored. |
| `gateway/requirements.lock` | Create. Pinned runtime versions from the tested dev venv. |
| `gateway/pyproject.toml` | Modify. Add the `segno` dependency and the `sisyphos-pair` script. |
| `gateway/tests/test_main.py`, `test_pki.py`, `test_enroll.py`, `test_pair.py`, `test_edge_config.py`, `test_edge.py`, `test_deploy.py` | Create. Tests. |

Conventions are the same as P1a:
- Code, comments and docstrings are in English. Text shown to Kağan in the CLI is in Turkish.
- Lines are at most 120 characters.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Run tests with `cd /mnt/2tb_ssd/sisyphos/gateway && .venv/bin/pytest -q`.
- Never send requests to `:11435` or `:11345` from tests.

---

### Task 1: The gateway listens on a unix socket in production

**Files:**
- Modify: `gateway/sisyphos_gateway/main.py`
- Modify: `gateway/sisyphos_gateway/config.py`
- Test: `gateway/tests/test_main.py`

- [ ] **Step 1: Write the failing tests**

```python
# gateway/tests/test_main.py
from pathlib import Path

from sisyphos_gateway.config import PROJECT_ROOT, Settings
from sisyphos_gateway.main import uvicorn_options


def test_a_unix_socket_when_sisyphos_uds_is_set():
    options = uvicorn_options({"SISYPHOS_UDS": "/run/sisyphos-gateway/gateway.sock"})
    assert options["uds"] == "/run/sisyphos-gateway/gateway.sock"
    assert "host" not in options and "port" not in options


def test_loopback_tcp_by_default():
    options = uvicorn_options({})
    assert (options["host"], options["port"]) == ("127.0.0.1", 11450)
    assert uvicorn_options({"SISYPHOS_PORT": "11460"})["port"] == 11460


def test_forwarded_headers_are_never_trusted():
    assert uvicorn_options({})["proxy_headers"] is False
    assert uvicorn_options({"SISYPHOS_UDS": "/tmp/s"})["proxy_headers"] is False


def test_the_capabilities_file_can_be_moved(monkeypatch, tmp_path):
    monkeypatch.delenv("SISYPHOS_CAPABILITIES", raising=False)
    assert Settings.from_env().capabilities_file == PROJECT_ROOT / "capabilities.yaml"
    monkeypatch.setenv("SISYPHOS_CAPABILITIES", str(tmp_path / "caps.yaml"))
    assert Settings.from_env().capabilities_file == tmp_path / "caps.yaml"
```

- [ ] **Step 2: Run them to see them fail**

Run: `.venv/bin/pytest -q tests/test_main.py`
Expected: FAIL. `uvicorn_options` cannot be imported, and the capabilities path ignores the environment.

- [ ] **Step 3: Implement**

`gateway/sisyphos_gateway/main.py` becomes:

```python
"""Entry point. Production listens on a unix socket that only Nginx can open (spec §3, P1b D2)."""

import logging
import os
from collections.abc import Mapping

import uvicorn

from .api import create_app
from .config import Settings


def uvicorn_options(environ: Mapping[str, str]) -> dict:
    """Where and how uvicorn listens: the socket in SISYPHOS_UDS, else loopback TCP for development."""
    common = {"proxy_headers": False, "ws_ping_interval": 25, "ws_ping_timeout": 20, "ws_max_size": 65536,
              "timeout_graceful_shutdown": 10, "log_level": "info"}
    uds = environ.get("SISYPHOS_UDS")
    if uds:
        return {**common, "uds": uds}
    return {**common, "host": "127.0.0.1", "port": int(environ.get("SISYPHOS_PORT", "11450"))}


def run() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    uvicorn.run(create_app(Settings.from_env()), **uvicorn_options(os.environ))


if __name__ == "__main__":
    run()
```

In `gateway/sisyphos_gateway/config.py`, `Settings.from_env` gains the capabilities path:

```python
    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            state_dir=Path(os.getenv("SISYPHOS_STATE", "/var/lib/sisyphos-gateway")),
            upstream_url=os.getenv("SISYPHOS_UPSTREAM", "http://127.0.0.1:11435"),
            capabilities_file=Path(os.getenv("SISYPHOS_CAPABILITIES", str(PROJECT_ROOT / "capabilities.yaml"))),
            model_disk=Path(os.getenv("SISYPHOS_MODEL_DISK", "/mnt/2tb_ssd/gguf_models")),
        )
```

- [ ] **Step 4: Run the whole suite**

Run: `.venv/bin/pytest -q`
Expected: all pass (304 + 4).

- [ ] **Step 5: Commit**

```bash
git add gateway/sisyphos_gateway/main.py gateway/sisyphos_gateway/config.py gateway/tests/test_main.py
git commit -m "gateway: listen on SISYPHOS_UDS in production, capabilities path from the environment"
```

---

### Task 2: PKI: the device CA, server, enrollment and device certificates

**Files:**
- Create: `gateway/sisyphos_gateway/pki.py`
- Test: `gateway/tests/test_pki.py`

- [ ] **Step 1: Write the failing tests**

```python
# gateway/tests/test_pki.py
import base64
import ipaddress
import stat
from datetime import timedelta

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

from sisyphos_gateway import pki


def csr_for(key, cn="ignored"):
    return (x509.CertificateSigningRequestBuilder()
            .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)]))
            .sign(key, hashes.SHA256()))


def pem(csr):
    return csr.public_bytes(serialization.Encoding.PEM)


def ips_of(cert):
    return cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value.get_values_for_type(
        x509.IPAddress)


def test_the_ca_is_a_self_signed_p256_ca_that_cannot_sign_sub_cas():
    key, cert = pki.create_ca()
    assert isinstance(key.curve, ec.SECP256R1)
    cert.verify_directly_issued_by(cert)
    constraints = cert.extensions.get_extension_for_class(x509.BasicConstraints)
    assert constraints.critical and constraints.value.ca and constraints.value.path_length == 0
    assert cert.extensions.get_extension_for_class(x509.KeyUsage).value.key_cert_sign
    assert cert.not_valid_after_utc - cert.not_valid_before_utc > timedelta(days=3640)


def test_the_server_certificate_carries_both_ips_and_is_issued_by_the_ca():
    ca_key, ca_cert = pki.create_ca()
    _, cert = pki.issue_server_cert(ca_key, ca_cert, ["203.0.113.10", "10.10.10.10"])
    cert.verify_directly_issued_by(ca_cert)
    assert ips_of(cert) == [ipaddress.ip_address("203.0.113.10"), ipaddress.ip_address("10.10.10.10")]
    assert cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value == x509.ExtendedKeyUsage(
        [ExtendedKeyUsageOID.SERVER_AUTH])
    assert not cert.extensions.get_extension_for_class(x509.BasicConstraints).value.ca
    with pytest.raises(pki.PkiError):
        pki.issue_server_cert(ca_key, ca_cert, [])


def test_the_enrollment_certificate_lives_ten_minutes():
    ca_key, ca_cert = pki.create_ca()
    _, cert = pki.issue_enroll_cert(ca_key, ca_cert, "10.10.10.10")
    cert.verify_directly_issued_by(ca_cert)
    assert ips_of(cert) == [ipaddress.ip_address("10.10.10.10")]
    assert cert.not_valid_after_utc - cert.not_valid_before_utc <= timedelta(minutes=15)


def test_a_device_certificate_takes_its_name_from_the_owner_not_the_csr():
    ca_key, ca_cert = pki.create_ca()
    csr = pki.validate_csr(pem(csr_for(ec.generate_private_key(ec.SECP256R1()), cn="admin")))
    cert = pki.issue_device_cert(ca_key, ca_cert, "pixel", csr)
    cert.verify_directly_issued_by(ca_cert)
    assert cert.subject.get_attributes_for_oid(NameOID.COMMON_NAME)[0].value == "pixel"
    assert cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value == x509.ExtendedKeyUsage(
        [ExtendedKeyUsageOID.CLIENT_AUTH])
    assert 0 < cert.serial_number < 2**127
    assert timedelta(days=725) < cert.not_valid_after_utc - cert.not_valid_before_utc < timedelta(days=735)
    with pytest.raises(pki.PkiError):
        pki.issue_device_cert(ca_key, ca_cert, "Bad Name", csr)


@pytest.mark.parametrize("make", [
    lambda: pem(csr_for(rsa.generate_private_key(public_exponent=65537, key_size=2048))),
    lambda: pem(csr_for(ec.generate_private_key(ec.SECP384R1()))),
    lambda: b"-----BEGIN CERTIFICATE REQUEST-----\nnot a csr\n-----END CERTIFICATE REQUEST-----\n",
    lambda: b"",
])
def test_csrs_with_the_wrong_key_or_shape_are_refused(make):
    with pytest.raises(pki.PkiError):
        pki.validate_csr(make())


def test_a_csr_with_a_broken_signature_is_refused():
    der = csr_for(ec.generate_private_key(ec.SECP256R1())).public_bytes(serialization.Encoding.DER)
    broken = bytearray(der)
    broken[-5] ^= 0x01  # inside the signature
    tampered = (b"-----BEGIN CERTIFICATE REQUEST-----\n" + base64.encodebytes(bytes(broken))
                + b"-----END CERTIFICATE REQUEST-----\n")
    with pytest.raises(pki.PkiError):
        pki.validate_csr(tampered)


def test_init_creates_a_verified_pki_with_strict_modes(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    assert pki.init_pki(paths, ["127.0.0.1"]) is True
    assert stat.S_IMODE(paths.root.stat().st_mode) == 0o700
    for private in (paths.ca_key, paths.server_key):
        assert stat.S_IMODE(private.stat().st_mode) == 0o600
    assert paths.server_chain.read_bytes() == paths.server_cert.read_bytes() + paths.ca_cert.read_bytes()
    pki.verify_pki(paths)
    assert [p.name for p in tmp_path.iterdir()] == ["pki"]  # no staging directory left behind


def test_init_keeps_a_valid_pki_and_stops_on_a_broken_one(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["127.0.0.1"])
    ca_before = paths.ca_cert.read_bytes()
    assert pki.init_pki(paths, ["127.0.0.1"]) is False
    assert paths.ca_cert.read_bytes() == ca_before
    paths.server_key.unlink()
    with pytest.raises(pki.PkiError, match="server.key"):
        pki.init_pki(paths, ["127.0.0.1"])


def test_a_failed_init_leaves_nothing(tmp_path, monkeypatch):
    def broken(*args, **kwargs):
        raise RuntimeError("disk full")

    monkeypatch.setattr(pki, "issue_server_cert", broken)
    with pytest.raises(RuntimeError):
        pki.init_pki(pki.PkiPaths(tmp_path / "pki"), ["127.0.0.1"])
    assert list(tmp_path.iterdir()) == []


def test_renewing_the_server_certificate_keeps_the_ca(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["203.0.113.10", "10.10.10.10"])
    ca_before = paths.ca_cert.read_bytes()
    pki.renew_server_cert(paths, ["198.51.100.7", "10.10.10.10"])
    assert paths.ca_cert.read_bytes() == ca_before
    server = x509.load_pem_x509_certificate(paths.server_cert.read_bytes())
    assert ips_of(server)[0] == ipaddress.ip_address("198.51.100.7")
    pki.verify_pki(paths)
    assert not list(paths.root.glob(".*.new"))
```

- [ ] **Step 2: Run them to see them fail**

Run: `.venv/bin/pytest -q tests/test_pki.py`
Expected: FAIL. `sisyphos_gateway.pki` does not exist.

- [ ] **Step 3: Implement `gateway/sisyphos_gateway/pki.py`**

```python
"""The Sisyphos device CA and its certificates: server, enrollment, device (spec §4.1, §4.2)."""

import ipaddress
import os
import re
import shutil
import tempfile
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

from cryptography import x509
from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

NAME_PATTERN = re.compile(r"^[a-z0-9][a-z0-9-]{0,31}$")
CA_LIFETIME = timedelta(days=3650)
SERVER_LIFETIME = timedelta(days=730)
DEVICE_LIFETIME = timedelta(days=730)
ENROLL_LIFETIME = timedelta(minutes=10)
BACKDATE = timedelta(minutes=5)  # tolerate a phone clock that runs a little behind
SPKI = (serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


class PkiError(Exception):
    pass


@dataclass(frozen=True)
class PkiPaths:
    root: Path

    @property
    def ca_key(self) -> Path:
        return self.root / "device-ca.key"

    @property
    def ca_cert(self) -> Path:
        return self.root / "device-ca.crt"

    @property
    def server_key(self) -> Path:
        return self.root / "server.key"

    @property
    def server_cert(self) -> Path:
        return self.root / "server.crt"

    @property
    def server_chain(self) -> Path:
        return self.root / "server-chain.crt"

    @property
    def files(self) -> tuple[Path, ...]:
        return self.ca_key, self.ca_cert, self.server_key, self.server_cert, self.server_chain


def _name(common_name: str) -> x509.Name:
    return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name)])


def _serial() -> int:
    """127 random bits: positive, never zero, under the 20-byte limit."""
    return (int.from_bytes(os.urandom(16), "big") >> 1) or 1


def _key_usage(*, sign_certs: bool) -> x509.KeyUsage:
    return x509.KeyUsage(digital_signature=not sign_certs, content_commitment=False, key_encipherment=False,
                         data_encipherment=False, key_agreement=False, key_cert_sign=sign_certs,
                         crl_sign=sign_certs, encipher_only=False, decipher_only=False)


def create_ca(now: datetime | None = None) -> tuple[ec.EllipticCurvePrivateKey, x509.Certificate]:
    now = now or datetime.now(timezone.utc)
    key = ec.generate_private_key(ec.SECP256R1())
    name = _name("Sisyphos Device CA")
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(_serial()).not_valid_before(now - BACKDATE).not_valid_after(now + CA_LIFETIME)
            .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
            .add_extension(_key_usage(sign_certs=True), critical=True)
            .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
            .sign(key, hashes.SHA256()))
    return key, cert


def _leaf(ca_key, ca_cert: x509.Certificate, common_name: str, public_key, lifetime: timedelta, usage,
          san: list | None = None, now: datetime | None = None) -> x509.Certificate:
    now = now or datetime.now(timezone.utc)
    builder = (x509.CertificateBuilder().subject_name(_name(common_name)).issuer_name(ca_cert.subject)
               .public_key(public_key).serial_number(_serial())
               .not_valid_before(now - BACKDATE).not_valid_after(now + lifetime)
               .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
               .add_extension(_key_usage(sign_certs=False), critical=True)
               .add_extension(x509.ExtendedKeyUsage([usage]), critical=False)
               .add_extension(x509.SubjectKeyIdentifier.from_public_key(public_key), critical=False)
               .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()),
                              critical=False))
    if san:
        builder = builder.add_extension(x509.SubjectAlternativeName(san), critical=False)
    return builder.sign(ca_key, hashes.SHA256())


def issue_server_cert(ca_key, ca_cert: x509.Certificate, ips: list[str], now: datetime | None = None,
                      lifetime: timedelta = SERVER_LIFETIME):
    if not ips:
        raise PkiError("The server certificate needs at least one IP address.")
    key = ec.generate_private_key(ec.SECP256R1())
    san = [x509.IPAddress(ipaddress.ip_address(ip)) for ip in ips]
    return key, _leaf(ca_key, ca_cert, "sisyphos", key.public_key(), lifetime, ExtendedKeyUsageOID.SERVER_AUTH,
                      san, now)


def issue_enroll_cert(ca_key, ca_cert: x509.Certificate, ip: str, now: datetime | None = None):
    """A short-lived server certificate for the enrollment listener, which never sees the nginx key (D3)."""
    return issue_server_cert(ca_key, ca_cert, [ip], now, lifetime=ENROLL_LIFETIME)


def validate_csr(data: bytes) -> x509.CertificateSigningRequest:
    """A CSR the CA may sign: readable, for an EC P-256 key, self-signed correctly. Its subject is ignored."""
    try:
        csr = x509.load_pem_x509_csr(data)
        key = csr.public_key()
        if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
            raise PkiError("The device key must be EC P-256.")
        signed = csr.is_signature_valid
    except (ValueError, TypeError, UnsupportedAlgorithm) as exc:
        raise PkiError("The CSR could not be read.") from exc
    if not signed:
        raise PkiError("The CSR signature is not valid.")
    return csr


def issue_device_cert(ca_key, ca_cert: x509.Certificate, name: str, csr: x509.CertificateSigningRequest,
                      now: datetime | None = None) -> x509.Certificate:
    if not NAME_PATTERN.match(name):
        raise PkiError("A device name is 1-32 lowercase letters, digits or '-'.")
    return _leaf(ca_key, ca_cert, name, csr.public_key(), DEVICE_LIFETIME, ExtendedKeyUsageOID.CLIENT_AUTH,
                 now=now)


def sha256_hex(cert: x509.Certificate) -> str:
    return cert.fingerprint(hashes.SHA256()).hex()


def pem(cert: x509.Certificate) -> bytes:
    return cert.public_bytes(serialization.Encoding.PEM)


def key_pem(key) -> bytes:
    return key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                             serialization.NoEncryption())


def write_private(path: Path, data: bytes) -> None:
    """Create a file that is 0600 from its first byte. Never overwrites."""
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "wb") as handle:
        handle.write(data)


def write_public(path: Path, data: bytes) -> None:
    path.write_bytes(data)
    path.chmod(0o644)


def load_ca(paths: PkiPaths):
    key = serialization.load_pem_private_key(paths.ca_key.read_bytes(), password=None)
    return key, x509.load_pem_x509_certificate(paths.ca_cert.read_bytes())


def _same_key(private_key, cert: x509.Certificate) -> bool:
    return private_key.public_key().public_bytes(*SPKI) == cert.public_key().public_bytes(*SPKI)


def verify_pki(paths: PkiPaths) -> None:
    """A complete, consistent PKI directory with strict modes, or PkiError naming what is wrong."""
    missing = [path.name for path in paths.files if not path.exists()]
    if missing:
        raise PkiError(f"{paths.root} is incomplete: {', '.join(missing)} missing.")
    if paths.root.stat().st_mode & 0o077:
        raise PkiError(f"{paths.root} must be 0700.")
    for private in (paths.ca_key, paths.server_key):
        if private.stat().st_mode & 0o077:
            raise PkiError(f"{private} must be 0600.")
    try:
        ca_key, ca_cert = load_ca(paths)
        server_key = serialization.load_pem_private_key(paths.server_key.read_bytes(), password=None)
        server_cert = x509.load_pem_x509_certificate(paths.server_cert.read_bytes())
        ca_cert.verify_directly_issued_by(ca_cert)
        server_cert.verify_directly_issued_by(ca_cert)
    except (ValueError, TypeError, InvalidSignature, UnsupportedAlgorithm) as exc:
        raise PkiError(f"{paths.root} does not verify: {exc}") from exc
    if not _same_key(ca_key, ca_cert) or not _same_key(server_key, server_cert):
        raise PkiError("A key does not match its certificate.")
    if paths.server_chain.read_bytes() != pem(server_cert) + pem(ca_cert):
        raise PkiError("server-chain.crt is not server.crt followed by device-ca.crt.")


def init_pki(paths: PkiPaths, ips: list[str], now: datetime | None = None) -> bool:
    """Create the CA and the server certificate once, atomically (spec §4.1, D9).

    Returns False when a valid PKI already exists. Raises PkiError when one exists but is broken:
    the CA is never replaced automatically, because every paired device depends on it.
    """
    if paths.root.exists():
        verify_pki(paths)
        return False
    paths.root.parent.mkdir(parents=True, exist_ok=True)
    staging = PkiPaths(Path(tempfile.mkdtemp(prefix=f".{paths.root.name}-", dir=paths.root.parent)))  # 0700
    try:
        ca_key, ca_cert = create_ca(now)
        server_key, server_cert = issue_server_cert(ca_key, ca_cert, ips, now)
        write_private(staging.ca_key, key_pem(ca_key))
        write_public(staging.ca_cert, pem(ca_cert))
        write_private(staging.server_key, key_pem(server_key))
        write_public(staging.server_cert, pem(server_cert))
        write_public(staging.server_chain, pem(server_cert) + pem(ca_cert))
        verify_pki(staging)
        os.rename(staging.root, paths.root)
    except BaseException:
        shutil.rmtree(staging.root, ignore_errors=True)
        raise
    return True


def renew_server_cert(paths: PkiPaths, ips: list[str], now: datetime | None = None) -> None:
    """A new server key and certificate, e.g. for a new public IP. The CA, and so every device, stays (D9)."""
    verify_pki(paths)
    ca_key, ca_cert = load_ca(paths)
    server_key, server_cert = issue_server_cert(ca_key, ca_cert, ips, now)
    staged = {paths.server_key: key_pem(server_key), paths.server_cert: pem(server_cert),
              paths.server_chain: pem(server_cert) + pem(ca_cert)}
    temporary: dict[Path, Path] = {}
    try:
        for target, data in staged.items():
            temp = target.with_name(f".{target.name}.new")
            temp.unlink(missing_ok=True)
            (write_private if target == paths.server_key else write_public)(temp, data)
            temporary[target] = temp
        for target, temp in temporary.items():
            os.replace(temp, target)
    finally:
        for temp in temporary.values():
            temp.unlink(missing_ok=True)
    verify_pki(paths)
```

- [ ] **Step 4: Run the tests**

Run: `.venv/bin/pytest -q tests/test_pki.py`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway/sisyphos_gateway/pki.py gateway/tests/test_pki.py
git commit -m "gateway: device CA, server, enrollment and device certificates; atomic PKI creation"
```

---

### Task 3: The enrollment listener, its unprivileged worker, and the client

**Files:**
- Create: `gateway/sisyphos_gateway/enroll.py`
- Test: `gateway/tests/test_enroll.py`

**Behaviour (spec §4.2, D3, D5):**

The listener (`EnrollServer`):
- Serves `GET /ca` and `POST /enroll {token, csr}` over TLS 1.3, using the **enrollment** chain: a 10-minute certificate plus the CA.
- Compares the token in constant time. Five wrong tokens close it.
- An invalid CSR is refused with `400` and does **not** spend the token.
- A valid CSR spends the token, whatever the owner then answers.
- Stops after one enrollment, a spent token, or the window.
- Every socket timeout is `min(10 s, time left)`, so a silent client cannot hold the listener past the window. The parent enforces the hard stop anyway (Task 4).
- Bodies are at most 16 KiB. Nothing is logged, so the token never reaches a terminal.

The worker (`python -m sisyphos_gateway.enroll worker`):
- Is the unprivileged half of `sisyphos-pair add`. In production it is `exec`'d as `sisyphos`. It never holds the CA key or the nginx key.
- Reads one JSON line of settings from stdin, then talks to the parent in JSON lines:
  - It sends `ready{address}` or `error{message}`.
  - For each valid enrollment it sends `csr{csr}` and waits for `chain{chain}` or `reject`.
  - With a chain, it writes the device to the database (as the database's owner), then answers the phone.
  - It finishes with `done{enrolled}`.
- An active device with the same name is an `error` before `ready`.

The client (`python -m sisyphos_gateway.enroll client --out DIR`):
- Does what the phone does.
- Reads the QR JSON from **stdin**, so the token is never in a process argument or shell history.
- Pins the CA, then posts a CSR over a verified channel.
- Writes `device.key` (0600), `device.crt` and `ca.crt`.

- [ ] **Step 1: Write the failing tests**

```python
# gateway/tests/test_enroll.py
import io
import json
import socket
import subprocess
import sys
import threading
import time

import pytest
from cryptography import x509
from cryptography.hazmat.primitives.asymmetric import ec

from sisyphos_gateway import enroll, pki
from sisyphos_gateway.store import Store


@pytest.fixture
def ca():
    ca_key, ca_cert = pki.create_ca()
    key, cert = pki.issue_enroll_cert(ca_key, ca_cert, "127.0.0.1")
    return {"key": ca_key, "cert": cert, "ca": ca_cert, "enroll_key": key}


def context_for(ca, tmp_path):
    chain = tmp_path / "chain.pem"
    chain.write_bytes(pki.pem(ca["cert"]) + pki.pem(ca["ca"]))
    key = tmp_path / "key.pem"
    key.write_bytes(pki.key_pem(ca["enroll_key"]))
    return enroll.server_context(chain, key)


def start(ca, tmp_path, approve=None, window=5.0, token="t" * 43):
    approve = approve or (lambda csr: pki.pem(pki.issue_device_cert(ca["key"], ca["ca"], "phone", csr))
                          + pki.pem(ca["ca"]))
    server = enroll.EnrollServer(("127.0.0.1", 0), context_for(ca, tmp_path), token, approve,
                                 ca_pem=pki.pem(ca["ca"]), window_s=window)
    host, port = server.address
    outcome = {}
    thread = threading.Thread(target=lambda: outcome.setdefault("result", server.serve()), daemon=True)
    thread.start()
    payload = {"v": 1, "name": "phone", "enroll": f"{host}:{port}", "token": token,
               "ca_sha256": pki.sha256_hex(ca["ca"])}
    return server, thread, outcome, payload


def new_key():
    return ec.generate_private_key(ec.SECP256R1())


def test_a_device_enrolls_and_gets_a_chain_that_ends_in_the_pinned_ca(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    key = new_key()
    chain = enroll.enroll(payload, key)
    thread.join(5)
    assert not thread.is_alive() and outcome["result"] is not None
    chain[0].verify_directly_issued_by(ca["ca"])
    assert chain[0].public_key().public_numbers() == key.public_key().public_numbers()


def test_a_ca_that_does_not_match_the_qr_pin_is_refused_before_anything_is_sent(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    with pytest.raises(pki.PkiError):
        enroll.enroll({**payload, "ca_sha256": "0" * 64}, new_key())
    assert server.closed is False  # nothing reached /enroll
    server.closed = True
    thread.join(5)


def test_a_wrong_token_is_refused_and_five_close_the_listener(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    for attempt in range(5):
        with pytest.raises(pki.PkiError, match="403"):
            enroll.enroll({**payload, "token": f"wrong-{attempt}"}, new_key())
    thread.join(5)
    assert not thread.is_alive() and outcome["result"] is None


def test_a_bad_csr_does_not_spend_the_token(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    status, body = server.handle(payload["token"], "not a csr")
    assert status == 400 and body["error"] == "bad_csr"
    assert len(enroll.enroll(payload, new_key())) == 2
    thread.join(5)


def test_the_owner_saying_no_spends_the_token(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path, approve=lambda csr: None)
    with pytest.raises(pki.PkiError, match="403"):
        enroll.enroll(payload, new_key())
    thread.join(5)
    assert outcome["result"] is None
    assert server.handle(payload["token"], "x")[0] == 410


def test_a_silent_client_cannot_hold_the_listener_past_the_window(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path, window=1.0)
    host, port = server.address
    started = time.monotonic()
    with socket.create_connection((host, port)):  # connects and never starts TLS
        thread.join(5)
    assert not thread.is_alive() and time.monotonic() - started < 3


def test_unknown_paths_and_oversized_bodies(ca, tmp_path):
    import http.client
    import ssl
    server, thread, outcome, payload = start(ca, tmp_path)
    context = ssl.create_default_context(cadata=pki.pem(ca["ca"]).decode())
    host, port = server.address
    connection = http.client.HTTPSConnection(host, port, context=context, timeout=5)
    connection.request("GET", "/")
    assert connection.getresponse().status == 404
    connection.close()
    connection = http.client.HTTPSConnection(host, port, context=context, timeout=5)
    connection.putrequest("POST", "/enroll")
    connection.putheader("Content-Type", "application/json")
    connection.putheader("Content-Length", str(enroll.MAX_BODY_BYTES + 1))
    connection.endheaders()  # no body: the listener must refuse on the header alone, and an unread body would reset
    assert connection.getresponse().status == 413
    connection.close()
    server.closed = True
    thread.join(5)


def test_the_channel_times_out_and_detects_a_closed_peer():
    import os
    read, write = os.pipe()
    channel = enroll.Channel(read, write)
    channel.write({"type": "ping"})
    assert channel.read(1.0) == {"type": "ping"}
    assert channel.read(0.05) is None
    os.close(write)
    assert channel.read(1.0) is None


def spawn_worker(ca, tmp_path, name="phone", window=5.0):
    child = subprocess.Popen([sys.executable, "-m", "sisyphos_gateway.enroll", "worker"], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, bufsize=0)
    channel = enroll.Channel(child.stdout.fileno(), child.stdin.fileno())
    channel.write({"name": name, "db": str(tmp_path / "state" / "gateway.sqlite"), "bind": "127.0.0.1:0",
                   "token": "k" * 43, "chain": (pki.pem(ca["cert"]) + pki.pem(ca["ca"])).decode(),
                   "key": pki.key_pem(ca["enroll_key"]).decode(), "ca": pki.pem(ca["ca"]).decode(),
                   "window": window})
    return child, channel


def test_the_worker_forwards_the_csr_and_records_the_device_it_is_given(ca, tmp_path):
    child, channel = spawn_worker(ca, tmp_path)
    ready = channel.read(10)
    assert ready["type"] == "ready"
    payload = {"name": "phone", "enroll": ready["address"], "token": "k" * 43, "ca_sha256": pki.sha256_hex(ca["ca"])}
    result = {}
    phone = threading.Thread(target=lambda: result.setdefault("chain", enroll.enroll(payload, new_key())))
    phone.start()
    forwarded = channel.read(10)
    assert forwarded["type"] == "csr"
    csr = pki.validate_csr(forwarded["csr"].encode())
    cert = pki.issue_device_cert(ca["key"], ca["ca"], "phone", csr)
    channel.write({"type": "chain", "chain": (pki.pem(cert) + pki.pem(ca["ca"])).decode()})
    assert channel.read(10) == {"type": "done", "enrolled": True}
    phone.join(10)
    assert child.wait(10) == 0
    assert pki.sha256_hex(result["chain"][0]) == pki.sha256_hex(cert)
    store = Store(tmp_path / "state" / "gateway.sqlite")
    assert store.device_by_fingerprint(pki.sha256_hex(cert))["name"] == "phone"
    store.close()


def test_the_worker_refuses_a_name_that_is_already_active(ca, tmp_path):
    store = Store(tmp_path / "state" / "gateway.sqlite")
    store.add_device("phone", "ab" * 32, "1")
    store.close()
    child, channel = spawn_worker(ca, tmp_path)
    message = channel.read(10)
    assert message["type"] == "error" and "revoke phone" in message["message"]
    assert child.wait(10) != 0


def test_the_client_reads_the_payload_from_stdin_and_writes_a_usable_identity(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    out = tmp_path / "id"
    assert enroll.main(["client", "--out", str(out)], stdin=io.StringIO(json.dumps(payload))) == 0
    thread.join(5)
    assert len(x509.load_pem_x509_certificates((out / "device.crt").read_bytes())) == 1
    assert (out / "device.key").stat().st_mode & 0o777 == 0o600
    assert (out / "ca.crt").read_bytes() == pki.pem(ca["ca"])
```

- [ ] **Step 2: Run them to see them fail**

Run: `.venv/bin/pytest -q tests/test_enroll.py`
Expected: FAIL. `sisyphos_gateway.enroll` does not exist.

- [ ] **Step 3: Implement `gateway/sisyphos_gateway/enroll.py`**

```python
"""Enrollment (spec §4.2, P1b D3, D5): the one-shot HTTPS listener, its unprivileged worker, and a client.

`python -m sisyphos_gateway.enroll worker` is started by `sisyphos-pair add` as the `sisyphos` user.
`python -m sisyphos_gateway.enroll client --out DIR < payload.json` does what the phone does.
"""

import argparse
import hmac
import http.client
import json
import os
import select
import ssl
import sys
import tempfile
import time
from collections.abc import Callable
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from . import pki
from .store import Store

MAX_BODY_BYTES = 16 * 1024
MAX_BAD_TOKENS = 5
SOCKET_TIMEOUT_SECONDS = 10.0
CLIENT_TIMEOUT_SECONDS = 130.0  # the owner answers in the terminal while the request waits
MAX_MESSAGE_BYTES = 1_000_000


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

    def write(self, message: dict) -> None:
        data = (json.dumps(message) + "\n").encode()
        while data:
            data = data[os.write(self._writer, data):]

    def read(self, timeout: float) -> dict | None:
        """The next message, or None on timeout or when the other side closed."""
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
        return json.loads(line)


class _Listener(HTTPServer):
    def __init__(self, bind: tuple[str, int], context: ssl.SSLContext, enroll: "EnrollServer"):
        self.context = context
        self.enroll = enroll
        super().__init__(bind, _Handler)

    def get_request(self):
        sock, address = self.socket.accept()
        sock.settimeout(max(0.1, min(SOCKET_TIMEOUT_SECONDS, self.enroll.remaining())))  # bounds TLS and reads
        return self.context.wrap_socket(sock, server_side=True), address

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
        self._reply(*self.server.enroll.handle(token, csr))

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
                 window_s: float = 120.0, clock: Callable[[], float] = time.monotonic):
        self.ca_pem = ca_pem
        self._token = token.encode()
        self._approve = approve
        self._clock = clock
        self._deadline = clock() + window_s
        self._bad_tokens = 0
        self.closed = False
        self.result: bytes | None = None
        self._listener = _Listener(bind, context, self)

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
            channel.write({"type": "error", "message": f"'{name}' adında etkin bir cihaz var. "
                                                       f"Önce iptal edin: sisyphos-pair revoke {name}"})
            return 1
        with tempfile.TemporaryDirectory() as folder:  # 0700; the context keeps the key after the files go
            chain_file, key_file = Path(folder) / "chain.pem", Path(folder) / "key.pem"
            chain_file.write_text(settings["chain"])
            pki.write_private(key_file, settings["key"].encode())
            context = server_context(chain_file, key_file)

        def approve(csr: x509.CertificateSigningRequest) -> bytes | None:
            channel.write({"type": "csr", "csr": csr.public_bytes(serialization.Encoding.PEM).decode()})
            answer = channel.read(server.remaining())
            if not answer or answer.get("type") != "chain":
                return None
            chain = answer["chain"].encode()
            device = x509.load_pem_x509_certificates(chain)[0]
            try:
                store.add_device(name, pki.sha256_hex(device), format(device.serial_number, "x"))
            except Exception as exc:  # the owner must see why; the phone only gets a refusal
                channel.write({"type": "error", "message": f"Cihaz kaydedilemedi: {exc}"})
                return None
            return chain

        server = EnrollServer(parse_address(settings["bind"]), context, settings["token"], approve,
                              ca_pem=settings["ca"].encode(), window_s=float(settings["window"]))
        host, port = server.address
        channel.write({"type": "ready", "address": f"{host}:{port}"})
        enrolled = server.serve() is not None
        channel.write({"type": "done", "enrolled": enrolled})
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
        return response.status, response.read()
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
    chain = x509.load_pem_x509_certificates(json.loads(raw)["chain"].encode())
    if pki.sha256_hex(chain[-1]) != payload["ca_sha256"]:
        raise pki.PkiError("The returned chain does not end in the pinned CA.")
    return chain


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
```

`approve` refers to `server`, which is assigned before `serve()` runs, so the closure is safe. The worker writes only protocol lines to stdout; errors go to stderr.

- [ ] **Step 4: Run the tests five times**

Run: `for i in 1 2 3 4 5; do .venv/bin/pytest -q tests/test_enroll.py | tail -1; done`
Expected: PASS every time.

- [ ] **Step 5: Commit**

```bash
git add gateway/sisyphos_gateway/enroll.py gateway/tests/test_enroll.py
git commit -m "gateway: enrollment listener, unprivileged worker and pinned-CA client"
```

---

### Task 4: The `sisyphos-pair` CLI

**Files:**
- Create: `gateway/sisyphos_gateway/pair.py`
- Modify: `gateway/pyproject.toml`. Add `"segno>=1.6"` to `dependencies` and `sisyphos-pair = "sisyphos_gateway.pair:main"` under `[project.scripts]`. Then run `.venv/bin/pip install -e '.[dev]'`.
- Test: `gateway/tests/test_pair.py`

**Behaviour (D3, D9):**

- **Root and core dumps:** every command requires root. `main` sets `RLIMIT_CORE` to 0 before it reads a key.
- **`init`:**
  - Creates the PKI once and atomically.
  - On a valid existing PKI it prints "kept" and exits 0.
  - On a broken PKI it stops with the reason.
- **`renew-server`:** issues a new server certificate for the current `host.env` addresses and keeps the CA. Then the edge must be reloaded.
- **`add`:**
  - Stays root and never touches the network or the database.
  - Loads the CA, issues a 10-minute enrollment certificate, then `exec`s the worker as `sisyphos` (`subprocess.Popen(..., user=, group=, extra_groups=[])`).
  - Validates every CSR the worker forwards a second time, asks the owner, checks the deadline again and only then signs.
  - Kills the worker at the deadline.
  - Prints the JSON payload only with `--show-json`, for the live test. The QR is always printed.
- **`list` and `revoke`:** drop to `sisyphos` before opening the database.
- **`host.env`:** `PUBLIC_IP` and `LAN_IP` must parse as IP addresses.

- [ ] **Step 1: Write the failing tests**

```python
# gateway/tests/test_pair.py
import os
import threading
import time
from types import SimpleNamespace

import pytest
from cryptography.hazmat.primitives.asymmetric import ec

from sisyphos_gateway import enroll, pair, pki
from sisyphos_gateway.store import Store


@pytest.fixture
def setup(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["203.0.113.10", "127.0.0.1"])
    ca_key, ca_cert = pki.load_ca(paths)
    return {"ca_key": ca_key, "ca_cert": ca_cert, "db": tmp_path / "state" / "gateway.sqlite"}


def add_in_thread(setup, name="pixel", answer=True, window=10.0):
    announced, ready, outcome = {}, threading.Event(), {}

    def announce(payload):
        announced.update(payload)
        ready.set()

    def run():
        outcome["ok"] = pair.run_add(name=name, ca_key=setup["ca_key"], ca_cert=setup["ca_cert"],
                                     enroll_ip="127.0.0.1", port=0, db=setup["db"], public="203.0.113.10:25565",
                                     lan="127.0.0.1:25565", window=window, announce=announce,
                                     approve_prompt=lambda prompt, timeout: answer)

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return thread, outcome, announced, ready


def test_add_pairs_a_device_and_records_its_fingerprint(setup):
    thread, outcome, payload, ready = add_in_thread(setup)
    assert ready.wait(10)
    assert payload["v"] == 1 and payload["public"] == "203.0.113.10:25565" and payload["name"] == "pixel"
    chain = enroll.enroll(payload, ec.generate_private_key(ec.SECP256R1()))
    thread.join(10)
    assert outcome["ok"] is True
    store = Store(setup["db"])
    device = store.device_by_fingerprint(pki.sha256_hex(chain[0]))
    store.close()
    assert device["name"] == "pixel" and device["serial"] == format(chain[0].serial_number, "x")


def test_the_owner_can_refuse(setup):
    thread, outcome, payload, ready = add_in_thread(setup, answer=False)
    assert ready.wait(10)
    with pytest.raises(pki.PkiError, match="403"):
        enroll.enroll(payload, ec.generate_private_key(ec.SECP256R1()))
    thread.join(10)
    assert outcome["ok"] is False
    store = Store(setup["db"])
    assert store.list_devices() == []
    store.close()


def test_an_active_name_is_refused_before_anything_listens(setup):
    store = Store(setup["db"])
    store.add_device("pixel", "ab" * 32, "1")
    store.close()
    thread, outcome, payload, ready = add_in_thread(setup)
    thread.join(10)
    assert outcome["ok"] is False and not ready.is_set()


def test_the_window_is_a_hard_limit(setup):
    started = time.monotonic()
    thread, outcome, payload, ready = add_in_thread(setup, window=1.0)
    assert ready.wait(10)
    thread.join(10)
    assert outcome["ok"] is False and time.monotonic() - started < 4


def test_the_worker_starts_isolated_from_the_callers_directory_and_environment(setup, monkeypatch):
    seen, real = {}, pair.subprocess.Popen

    def spy(args, **kwargs):
        seen.update(args=args, **kwargs)
        return real(args, **kwargs)

    monkeypatch.setattr(pair.subprocess, "Popen", spy)
    monkeypatch.setenv("PYTHONPATH", "/tmp/evil")
    monkeypatch.setenv("OPENSSL_CONF", "/tmp/evil.cnf")
    thread, outcome, payload, ready = add_in_thread(setup, window=1.0)
    thread.join(10)
    assert seen["args"][1:4] == ["-I", "-m", "sisyphos_gateway.enroll"] and seen["cwd"] == "/"
    assert set(seen["env"]) == {"PATH", "LC_ALL"}


def test_the_parent_does_not_trust_the_workers_csr_check(setup):
    answer = pair.answer_csr({"type": "csr", "csr": "garbage"}, name="pixel", ca_key=setup["ca_key"],
                             ca_cert=setup["ca_cert"], deadline=time.monotonic() + 10,
                             approve_prompt=lambda prompt, timeout: pytest.fail("must not ask"))
    assert answer == {"type": "reject"}


def test_an_answer_after_the_deadline_is_a_refusal(setup):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.x509.oid import NameOID
    csr = (x509.CertificateSigningRequestBuilder()
           .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "x")]))
           .sign(ec.generate_private_key(ec.SECP256R1()), hashes.SHA256()))
    message = {"type": "csr", "csr": csr.public_bytes(serialization.Encoding.PEM).decode()}

    def slow_yes(prompt, timeout):
        time.sleep(0.2)
        return True

    answer = pair.answer_csr(message, name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"],
                             deadline=time.monotonic() + 0.1, approve_prompt=slow_yes)
    assert answer == {"type": "reject"}


def test_ask_accepts_only_yes_and_times_out():
    read, write = os.pipe()
    os.write(write, b"e\n")
    assert pair.ask("?", 1.0, stream=os.fdopen(read)) is True
    read, write = os.pipe()
    assert pair.ask("?", 0.05, stream=os.fdopen(read)) is False
    read, write = os.pipe()
    os.write(write, b"\n")
    assert pair.ask("?", 1.0, stream=os.fdopen(read)) is False


def test_drop_privileges_sets_groups_then_gid_then_uid(monkeypatch):
    calls, ids = [], {"uid": 0, "gid": 0}
    monkeypatch.setattr(pair.pwd, "getpwnam", lambda user: SimpleNamespace(pw_uid=990, pw_gid=991))
    monkeypatch.setattr(pair.os, "geteuid", lambda: ids["uid"])
    monkeypatch.setattr(pair.os, "getuid", lambda: ids["uid"])
    monkeypatch.setattr(pair.os, "getgid", lambda: ids["gid"])
    monkeypatch.setattr(pair.os, "setgroups", lambda groups: calls.append(("groups", groups)))

    def setgid(gid):
        calls.append(("gid", gid))
        ids["gid"] = gid

    def setuid(uid):
        calls.append(("uid", uid))
        ids["uid"] = uid

    monkeypatch.setattr(pair.os, "setgid", setgid)
    monkeypatch.setattr(pair.os, "setuid", setuid)
    pair.drop_privileges("sisyphos")
    assert calls == [("groups", []), ("gid", 991), ("uid", 990)]


def test_drop_privileges_does_nothing_without_root(monkeypatch):
    monkeypatch.setattr(pair.os, "geteuid", lambda: 1000)
    monkeypatch.setattr(pair.pwd, "getpwnam", lambda user: pytest.fail("must not look the user up"))
    pair.drop_privileges("sisyphos")


def test_main_refuses_without_root(monkeypatch, capsys):
    monkeypatch.setattr(pair.os, "geteuid", lambda: 1000)
    assert pair.main(["list"]) == 1
    assert "sudo" in capsys.readouterr().err


def test_host_env_is_data_and_its_addresses_are_checked(tmp_path):
    env = tmp_path / "host.env"
    env.write_text('# comment\nPUBLIC_IP="203.0.113.10"\nLAN_IP=10.10.10.10\n\n')
    assert pair.read_host_env(env) == {"PUBLIC_IP": "203.0.113.10", "LAN_IP": "10.10.10.10"}
    env.write_text("PUBLIC_IP=$(touch /tmp/pwned)\n")
    with pytest.raises(SystemExit, match="PUBLIC_IP"):
        pair.read_host_env(env)
```

- [ ] **Step 2: Run them to see them fail**

Run: `.venv/bin/pytest -q tests/test_pair.py`
Expected: FAIL. `sisyphos_gateway.pair` does not exist.

- [ ] **Step 3: Implement `gateway/sisyphos_gateway/pair.py`**

```python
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
```

In production the worker is started as `sisyphos`. Its interpreter is `sys.executable`, the release venv's Python under `/opt/sisyphos-gateway/current`, which `sisyphos` can read and execute.

- [ ] **Step 4: Run the tests and the whole suite**

Run: `for i in 1 2 3; do .venv/bin/pytest -q tests/test_pair.py | tail -1; done; .venv/bin/pytest -q`
Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git add gateway/sisyphos_gateway/pair.py gateway/tests/test_pair.py gateway/pyproject.toml
git commit -m "gateway: sisyphos-pair (root signer, unprivileged listener worker, init, renew-server, list, revoke)"
```

---

### Task 5: The edge nginx template and its renderer

**Files:**
- Create: `deploy/edge/nginx.conf.template`
- Create: `gateway/sisyphos_gateway/edge.py`
- Test: `gateway/tests/test_edge_config.py`

**Template rules:**
- nginx does **not** inherit `proxy_set_header` into a location that sets any of its own. So every location repeats both identity headers.
- `underscores_in_headers` stays off (the default), so an `X_Client_Cert` header from a client is dropped.

- [ ] **Step 1: Write the failing tests**

```python
# gateway/tests/test_edge_config.py
import re
import shutil
import subprocess
from pathlib import Path

import pytest

from sisyphos_gateway import edge, pki

TEMPLATE = Path(__file__).resolve().parents[2] / "deploy" / "edge" / "nginx.conf.template"
NGINX = shutil.which("nginx") or ("/usr/sbin/nginx" if Path("/usr/sbin/nginx").exists() else None)


def values(tmp_path, paths, socket_path):
    for name in ("run", "log"):
        (tmp_path / name).mkdir(exist_ok=True)
    return {"USER_LINE": "", "RUN_DIR": str(tmp_path / "run"), "LOG_DIR": str(tmp_path / "log"),
            "LISTEN": "127.0.0.1:28444", "GATEWAY_SOCKET": str(socket_path),
            "SERVER_CHAIN": str(paths.server_chain), "SERVER_KEY": str(paths.server_key),
            "DEVICE_CA": str(paths.ca_cert)}


def test_render_fills_every_placeholder_and_refuses_gaps():
    assert edge.render("a @X@ b", {"X": "1"}) == "a 1 b"
    with pytest.raises(ValueError, match="@Y@"):
        edge.render("@X@ @Y@", {"X": "1"})


def test_every_proxied_location_writes_both_identity_headers():
    text = TEMPLATE.read_text()
    locations = re.findall(r"location [^{]+\{(.*?)\n        \}", text, re.S)
    proxied = [body for body in locations if "proxy_pass" in body]
    assert len(proxied) == 3
    for body in proxied:
        assert "proxy_set_header X-Client-Verify $ssl_client_verify;" in body
        assert "proxy_set_header X-Client-Cert $ssl_client_escaped_cert;" in body
    assert "ssl_verify_client on;" in text and "ssl_protocols TLSv1.3;" in text
    assert "underscores_in_headers on" not in text
    events = next(body for body in locations if "$connection_upgrade" in body)
    assert "limit_conn perip 8;" in events and "limit_req zone=ws" in events
    assert "client_header_timeout 10s;" in text


@pytest.mark.skipif(NGINX is None, reason="nginx is not installed")
def test_the_rendered_config_passes_nginx_t(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["127.0.0.1"])
    conf = tmp_path / "nginx.conf"
    conf.write_text(edge.render(TEMPLATE.read_text(), values(tmp_path, paths, tmp_path / "run" / "g.sock")))
    result = subprocess.run([NGINX, "-t", "-q", "-e", str(tmp_path / "log" / "error.log"), "-p", str(tmp_path),
                             "-c", str(conf)], capture_output=True, text=True)
    assert result.returncode == 0, result.stderr
```

- [ ] **Step 2: Run them to see them fail**

Run: `.venv/bin/pytest -q tests/test_edge_config.py`
Expected: FAIL. `sisyphos_gateway.edge` and the template do not exist.

- [ ] **Step 3: Write `deploy/edge/nginx.conf.template`**

```nginx
# Sisyphos edge (spec §3, P1b D1-D2). Rendered by `python -m sisyphos_gateway.edge` (placeholders: upper-case
# words between at-signs).
# A separate nginx instance: the system nginx.service and its sites are not involved.
@USER_LINE@
worker_processes 1;
pid @RUN_DIR@/edge.pid;
error_log @LOG_DIR@/error.log warn;

events {
    worker_connections 1024;
}

http {
    default_type application/octet-stream;
    server_tokens off;
    client_body_temp_path @RUN_DIR@/body;
    proxy_temp_path @RUN_DIR@/proxy;
    fastcgi_temp_path @RUN_DIR@/fastcgi;
    uwsgi_temp_path @RUN_DIR@/uwsgi;
    scgi_temp_path @RUN_DIR@/scgi;

    log_format edge '$time_iso8601 $remote_addr "$request" $status $body_bytes_sent $request_time '
                    'verify=$ssl_client_verify';
    access_log @LOG_DIR@/access.log edge;

    limit_req_zone $binary_remote_addr zone=api:1m rate=20r/s;
    limit_req_zone $binary_remote_addr zone=ws:1m rate=1r/s;
    limit_conn_zone $binary_remote_addr zone=perip:1m;
    limit_req_status 429;
    limit_conn_status 429;

    upstream gateway {
        server unix:@GATEWAY_SOCKET@;
        keepalive 8;
    }

    map $http_upgrade $connection_upgrade {
        default upgrade;
        ''      '';
    }

    server {
        listen @LISTEN@ ssl;

        ssl_protocols TLSv1.3;
        ssl_certificate @SERVER_CHAIN@;
        ssl_certificate_key @SERVER_KEY@;
        ssl_client_certificate @DEVICE_CA@;
        ssl_verify_client on;
        ssl_verify_depth 1;
        ssl_session_cache shared:edge:1m;
        ssl_session_timeout 1h;
        ssl_session_tickets off;

        client_max_body_size 1m;
        client_header_timeout 10s;  # also bounds the TLS handshake (nginx 1.24 has no ssl_handshake_timeout)
        client_body_timeout 30s;
        send_timeout 60s;
        keepalive_timeout 75s;

        location = /api/v1/events {
            limit_req zone=ws burst=10 nodelay;
            limit_conn perip 8;
            proxy_pass http://gateway;
            proxy_http_version 1.1;
            proxy_set_header X-Client-Verify $ssl_client_verify;
            proxy_set_header X-Client-Cert $ssl_client_escaped_cert;
            proxy_set_header Upgrade $http_upgrade;
            proxy_set_header Connection $connection_upgrade;
            proxy_read_timeout 1h;
            proxy_send_timeout 1h;
        }

        location = /api/v1/uploads {
            client_max_body_size 21m;
            limit_req zone=api burst=40 nodelay;
            proxy_pass http://gateway;
            proxy_http_version 1.1;
            proxy_set_header X-Client-Verify $ssl_client_verify;
            proxy_set_header X-Client-Cert $ssl_client_escaped_cert;
            proxy_set_header Connection "";
            proxy_request_buffering off;
        }

        location /api/v1/ {
            limit_req zone=api burst=40 nodelay;
            proxy_pass http://gateway;
            proxy_http_version 1.1;
            proxy_set_header X-Client-Verify $ssl_client_verify;
            proxy_set_header X-Client-Cert $ssl_client_escaped_cert;
            proxy_set_header Connection "";
        }

        location / {
            return 404;
        }
    }
}
```

- [ ] **Step 4: Write `gateway/sisyphos_gateway/edge.py`**

```python
"""Render the edge nginx configuration (P1b D1). Used by deploy/install-gateway.sh and the tests."""

import argparse
import re
from pathlib import Path

PLACEHOLDER = re.compile(r"@[A-Z_]+@")


def render(template: str, values: dict[str, str]) -> str:
    text = template
    for key, value in values.items():
        text = text.replace(f"@{key}@", value)
    missing = sorted(set(PLACEHOLDER.findall(text)))
    if missing:
        raise ValueError(f"Unfilled placeholders: {', '.join(missing)}")
    return text


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Render the Sisyphos edge nginx configuration.")
    parser.add_argument("--template", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--set", action="append", default=[], metavar="KEY=VALUE")
    args = parser.parse_args(argv)
    values = dict(item.split("=", 1) for item in args.set)
    args.out.write_text(render(args.template.read_text(), values))
    args.out.chmod(0o644)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
```

- [ ] **Step 5: Run the tests**

Run: `.venv/bin/pytest -q tests/test_edge_config.py`
Expected: PASS, with `nginx -t` succeeding without root.

- [ ] **Step 6: Commit**

```bash
git add deploy/edge/nginx.conf.template gateway/sisyphos_gateway/edge.py gateway/tests/test_edge_config.py
git commit -m "deploy: edge nginx template with mTLS, header overwrite per location, body limits"
```

---

### Task 6: Integration test: unprivileged nginx in front of the gateway on a socket

**Files:**
- Test: `gateway/tests/test_edge.py`

This is spec §12 "Nginx (host integration)", run without root. The test starts:
- the gateway app on a unix socket, with the in-process fake upstream;
- the rendered template in nginx on a free loopback port.

Then it drives the stack over TLS.

A unix socket path must fit in 108 bytes (`sun_path`). nginx refuses a longer one with "too long path in the unix domain socket", and so does `bind()`. pytest's default temporary directories (`/tmp/pytest-of-<user>/…`) are short enough. If a run uses a long `--basetemp`, create the socket directory with `tempfile.mkdtemp(dir="/tmp")` instead. Production uses `/run/sisyphos-gateway/gateway.sock`.

- [ ] **Step 1: Write the test**

```python
# gateway/tests/test_edge.py
"""The edge in front of the gateway: mTLS, identity headers, WebSocket, body limits (spec §3, §4.3, §12)."""

import json
import shutil
import socket
import ssl
import subprocess
import threading
import time
from pathlib import Path
from urllib.parse import quote

import httpx
import pytest
import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from websockets.sync.client import connect

from sisyphos_gateway import edge, pki
from sisyphos_gateway.api import create_app
from sisyphos_gateway.config import Settings
from sisyphos_gateway.store import Store
from tests.fake_upstream import FakeUpstream

NGINX = shutil.which("nginx") or ("/usr/sbin/nginx" if Path("/usr/sbin/nginx").exists() else None)
pytestmark = pytest.mark.skipif(NGINX is None, reason="nginx is not installed")
TEMPLATE = Path(__file__).resolve().parents[2] / "deploy" / "edge" / "nginx.conf.template"
CAPABILITIES = "default_text: muse-fast\ndefault_vision: qwen3.8-27b\nmodels: {}\n"


def wait(condition, timeout=10.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if condition():
            return
        time.sleep(0.05)
    raise AssertionError("condition not met in time")


def free_port() -> int:
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def port_open(port: int) -> bool:
    with socket.socket() as probe:
        return probe.connect_ex(("127.0.0.1", port)) == 0


def make_device(ca_key, ca_cert, name: str, folder: Path) -> dict:
    key = ec.generate_private_key(ec.SECP256R1())
    csr = (x509.CertificateSigningRequestBuilder()
           .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])).sign(key, hashes.SHA256()))
    cert = pki.issue_device_cert(ca_key, ca_cert, name, csr)
    folder.mkdir(parents=True, exist_ok=True)
    (folder / f"{name}.key").write_bytes(pki.key_pem(key))
    (folder / f"{name}.crt").write_bytes(pki.pem(cert))
    return {"name": name, "cert": cert, "crt": folder / f"{name}.crt", "key": folder / f"{name}.key",
            "header": quote(pki.pem(cert).decode(), safe="")}


@pytest.fixture(scope="module")
def stack(tmp_path_factory):
    root = tmp_path_factory.mktemp("edge")
    paths = pki.PkiPaths(root / "pki")
    pki.init_pki(paths, ["127.0.0.1"])
    ca_key, ca_cert = pki.load_ca(paths)
    devices = {name: make_device(ca_key, ca_cert, name, root / "devices") for name in ("phone", "other", "lost")}
    caps = root / "capabilities.yaml"
    caps.write_text(CAPABILITIES)
    settings = Settings(state_dir=root / "state", capabilities_file=caps, model_disk=root, auth_cache_seconds=0.0)
    store = Store(settings.db_path)
    for device in devices.values():
        store.add_device(device["name"], pki.sha256_hex(device["cert"]), format(device["cert"].serial_number, "x"))
    store.revoke_device("lost")
    store.close()

    run = root / "run"
    run.mkdir(mode=0o750)
    socket_path = run / "gateway.sock"
    fake = FakeUpstream()
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    server = uvicorn.Server(uvicorn.Config(app, uds=str(socket_path), log_level="warning"))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    wait(lambda: server.started and socket_path.exists())

    port = free_port()
    for name in ("edge-run", "edge-log"):
        (root / name).mkdir()
    conf = root / "nginx.conf"
    conf.write_text(edge.render(TEMPLATE.read_text(), {
        "USER_LINE": "", "RUN_DIR": str(root / "edge-run"), "LOG_DIR": str(root / "edge-log"),
        "LISTEN": f"127.0.0.1:{port}", "GATEWAY_SOCKET": str(socket_path), "SERVER_CHAIN": str(paths.server_chain),
        "SERVER_KEY": str(paths.server_key), "DEVICE_CA": str(paths.ca_cert)}))
    nginx = [NGINX, "-e", str(root / "edge-log" / "error.log"), "-p", str(root), "-c", str(conf)]
    subprocess.run(nginx, check=True)
    wait(lambda: port_open(port))
    yield {"url": f"https://127.0.0.1:{port}", "wss": f"wss://127.0.0.1:{port}", "ca": paths.ca_cert,
           "root": root, **devices}
    subprocess.run([*nginx, "-s", "quit"], check=False)
    server.should_exit = True
    thread.join(10)


def tls(stack, device=None, maximum=None) -> ssl.SSLContext:
    context = ssl.create_default_context(cafile=str(stack["ca"]))
    if device:
        context.load_cert_chain(device["crt"], device["key"])
    if maximum:
        context.maximum_version = maximum
    return context


def client(stack, device=None) -> httpx.Client:
    return httpx.Client(base_url=stack["url"], verify=tls(stack, device), timeout=15)


def test_without_a_client_certificate_nginx_answers_400_itself(stack):
    with client(stack) as plain:
        response = plain.get("/api/v1/hello")
    assert response.status_code == 400 and "No required SSL certificate" in response.text


def test_a_certificate_from_another_ca_is_refused(stack, tmp_path):
    stranger = pki.PkiPaths(tmp_path / "stranger")
    pki.init_pki(stranger, ["127.0.0.1"])
    key, cert = pki.load_ca(stranger)
    impostor = make_device(key, cert, "phone", tmp_path / "impostor")
    with client(stack, impostor) as other:
        assert other.get("/api/v1/hello").status_code == 400


def test_a_paired_device_reaches_the_gateway(stack):
    with client(stack, stack["phone"]) as phone:
        response = phone.get("/api/v1/hello")
    assert response.status_code == 200 and response.json()["device"] == "phone"


def test_forged_identity_headers_never_win(stack):
    forged = {"X-Client-Verify": "SUCCESS", "X-Client-Cert": stack["other"]["header"],
              "X_Client_Cert": stack["other"]["header"]}
    with client(stack, stack["phone"]) as phone:
        assert phone.get("/api/v1/hello", headers=forged).json()["device"] == "phone"
    with client(stack, stack["lost"]) as lost:  # a revoked certificate plus a forged valid identity
        assert lost.get("/api/v1/hello", headers=forged).status_code == 403
        upload = lost.post("/api/v1/uploads", headers=forged, files={"file": ("a.txt", b"hello", "text/plain")})
        assert upload.status_code == 403
    with pytest.raises(Exception) as closed:
        with connect(f"{stack['wss']}/api/v1/events", ssl=tls(stack, stack["lost"]),
                     additional_headers=forged, open_timeout=10) as ws:
            ws.send(json.dumps({"type": "hello", "data": {"last_seq": 0, "app_version": "edge-test"}}))
            ws.recv(timeout=10)
    assert "4403" in str(closed.value)


def test_the_websocket_upgrade_reaches_the_event_stream(stack):
    with client(stack, stack["phone"]) as phone:
        created = phone.post("/api/v1/conversations", json={"title": "edge"})
        assert created.status_code == 201
        conversation_id = created.json()["id"]
        # creating publishes nothing; renaming publishes conversation.updated (routes/conversations.py)
        assert phone.patch(f"/api/v1/conversations/{conversation_id}", json={"title": "edge 2"}).status_code == 200
    with connect(f"{stack['wss']}/api/v1/events", ssl=tls(stack, stack["phone"]), open_timeout=10) as ws:
        ws.send(json.dumps({"type": "hello", "data": {"last_seq": 0, "app_version": "edge-test"}}))
        frame = json.loads(ws.recv(timeout=10))
    assert frame["type"] == "conversation.updated" and frame["data"]["conversation_id"] == conversation_id
    assert isinstance(frame["seq"], int)


def test_body_limits(stack):
    with client(stack, stack["phone"]) as phone:
        too_big_json = phone.post("/api/v1/conversations", content=b"{" + b" " * (1024 * 1024) + b"}",
                                  headers={"Content-Type": "application/json"})
        assert too_big_json.status_code == 413
        too_big_upload = phone.post("/api/v1/uploads",
                                    files={"file": ("a.txt", b"x" * (21 * 1024 * 1024 + 1), "text/plain")})
        assert too_big_upload.status_code == 413
        fine_upload = phone.post("/api/v1/uploads",
                                 files={"file": ("b.txt", b"y" * (2 * 1024 * 1024), "text/plain")})
        assert fine_upload.status_code == 201


def test_other_paths_and_old_tls_are_refused(stack):
    with client(stack, stack["phone"]) as phone:
        assert phone.get("/").status_code == 404
    old = tls(stack, stack["phone"], maximum=ssl.TLSVersion.TLSv1_2)
    with pytest.raises(httpx.ConnectError):
        httpx.get(f"{stack['url']}/api/v1/hello", verify=old, timeout=10)
```

- [ ] **Step 2: Run it**

Run: `for i in 1 2 3; do .venv/bin/pytest -q tests/test_edge.py | tail -1; done`
Expected: PASS three times.

If a test fails because of the stack rather than the edge (for example the event frame shape, or the upload route's rules for text files), read the route and fix the **test's expectation**, keeping what the test claims. If the template is at fault, fix the template and re-run Task 5's tests.

- [ ] **Step 3: Run the whole suite**

Run: `.venv/bin/pytest -q`
Expected: all pass.

- [ ] **Step 4: Commit**

```bash
git add gateway/tests/test_edge.py
git commit -m "gateway: edge integration test (unprivileged nginx, gateway on a unix socket)"
```

---

### Task 7: Lock file, systemd units, install script, host.env example

**Files:**
- Create: `gateway/requirements.lock`
- Create: `deploy/systemd/sisyphos-gateway.service`
- Create: `deploy/systemd/sisyphos-edge.service`
- Create: `deploy/install-gateway.sh` (mode 0755)
- Create: `deploy/host.env.example`
- Test: `gateway/tests/test_deploy.py`

**Install model (D10):**

- **Source:** the script installs only what is **committed**. It refuses to run if `gateway/` or `deploy/` has uncommitted changes. It then exports `HEAD` with `git archive` into a temporary directory, so the build never writes root-owned files into the checkout.
- **One venv per release:** each release gets its own venv at `/opt/sisyphos-gateway/releases/<sha>`. It is built from the lock with `--no-build-isolation` (`setuptools` is pinned in the lock), checked with `pip check` and an import, and marked complete.
- **Switching:** the script then switches `/opt/sisyphos-gateway/current` atomically.
- **Rollback:** point `current` back to the previous release and restart.
- **`host.env`:** read as data. Only `PUBLIC_IP` and `LAN_IP` are taken, and both are validated as IP addresses.

- [ ] **Step 1: Write the failing tests**

```python
# gateway/tests/test_deploy.py
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "deploy" / "install-gateway.sh"


def unit(name: str) -> dict[str, list[str]]:
    values: dict[str, list[str]] = {}
    for line in (ROOT / "deploy" / "systemd" / name).read_text().splitlines():
        if "=" in line and not line.startswith(("#", "[")):
            key, value = line.split("=", 1)
            values.setdefault(key.strip(), []).append(value.strip())
    return values


def test_the_gateway_runs_unprivileged_on_its_socket_from_the_current_release():
    gateway = unit("sisyphos-gateway.service")
    assert gateway["User"] == ["sisyphos"] and gateway["Group"] == ["sisyphos"]
    assert gateway["ExecStart"] == ["/opt/sisyphos-gateway/current/bin/sisyphos-gateway"]
    assert "SISYPHOS_UDS=/run/sisyphos-gateway/gateway.sock" in gateway["Environment"]
    assert "SISYPHOS_CAPABILITIES=/etc/sisyphos/capabilities.yaml" in gateway["Environment"]
    assert gateway["RuntimeDirectoryMode"] == ["0750"] and gateway["StateDirectoryMode"] == ["0700"]
    assert gateway["NoNewPrivileges"] == ["yes"] and gateway["ProtectSystem"] == ["strict"]
    assert gateway["CapabilityBoundingSet"] == [""]


def test_the_edge_unit_and_the_install_script_agree():
    script = SCRIPT.read_text()
    edge = unit("sisyphos-edge.service")
    assert all("/etc/sisyphos/edge/nginx.conf" in line for line in edge["ExecStart"] + edge["ExecStartPre"])
    assert edge["PIDFile"] == ["/run/sisyphos-edge/edge.pid"] and "RUN_DIR=/run/sisyphos-edge" in script
    assert "user www-data sisyphos;" in script  # workers join the gateway's group to open its socket (D2)
    assert "GATEWAY_SOCKET=/run/sisyphos-gateway/gateway.sock" in script


def test_the_install_script_treats_host_env_as_data_and_installs_only_committed_code():
    script = SCRIPT.read_text()
    assert not re.search(r"(?m)^\s*(source|\.)\s", script)  # host.env is never executed
    assert "read_ip PUBLIC_IP" in script and "read_ip LAN_IP" in script
    assert "git -C \"$REPO\" -c safe.directory=\"$REPO\" archive" in script
    assert "status --porcelain -- gateway deploy" in script
    assert "--no-build-isolation" in script and "pip\" check" in script


def test_the_install_script_never_does_the_cutover():
    script = SCRIPT.read_text()
    for forbidden in ("ufw ", "docker ", "systemctl enable", "systemctl start"):
        assert forbidden not in script


def test_the_install_script_is_valid_bash():
    subprocess.run(["bash", "-n", str(SCRIPT)], check=True)


def test_the_host_env_example_uses_a_documentation_address():
    text = (ROOT / "deploy" / "host.env.example").read_text()
    assert "PUBLIC_IP=203.0.113.10" in text and "LAN_IP=10.10.10.10" in text


def test_the_lock_pins_every_runtime_dependency_and_the_build_backend():
    lock = (ROOT / "gateway" / "requirements.lock").read_text().replace("_", "-")
    for name in ("fastapi", "uvicorn", "httpx", "cryptography", "segno", "pillow", "pypdf", "pyyaml",
                 "python-multipart", "websockets", "setuptools"):
        assert re.search(rf"(?im)^{re.escape(name)}==", lock), name
    assert not re.search(r"(?im)^(pytest|pip|sisyphos-gateway)\b", lock)
```

- [ ] **Step 2: Run them to see them fail**

Run: `.venv/bin/pytest -q tests/test_deploy.py`
Expected: FAIL. None of the files exist.

- [ ] **Step 3: Generate the lock from the tested venv**

```bash
cd /mnt/2tb_ssd/sisyphos/gateway
.venv/bin/pip install --quiet 'setuptools>=69'
.venv/bin/pip freeze --all --exclude-editable \
    | grep -viE '^(pip|pytest|iniconfig|pluggy|pygments|sisyphos-gateway)[=@ ]' > requirements.lock
```

Expected: one `name==version` line per package, including `setuptools`, `segno`, `anyio` (a runtime dependency of httpx and starlette) and `uvloop`.

- [ ] **Step 4: Write `deploy/host.env.example`**

```bash
# Copy to deploy/host.env (git-ignored) and fill in the real public address. Never commit host.env.
# Read as data by the install script and sisyphos-pair: only PUBLIC_IP and LAN_IP, both IP addresses.
PUBLIC_IP=203.0.113.10
LAN_IP=10.10.10.10
```

- [ ] **Step 5: Write `deploy/systemd/sisyphos-gateway.service`**

```ini
[Unit]
Description=Sisyphos gateway: the Android app's API behind sisyphos-edge (spec §3)
After=network-online.target
Wants=network-online.target

[Service]
Type=exec
User=sisyphos
Group=sisyphos
Environment=SISYPHOS_STATE=/var/lib/sisyphos-gateway
Environment=SISYPHOS_UDS=/run/sisyphos-gateway/gateway.sock
Environment=SISYPHOS_CAPABILITIES=/etc/sisyphos/capabilities.yaml
Environment=SISYPHOS_UPSTREAM=http://127.0.0.1:11435
Environment=SISYPHOS_MODEL_DISK=/mnt/2tb_ssd/gguf_models
ExecStart=/opt/sisyphos-gateway/current/bin/sisyphos-gateway
StateDirectory=sisyphos-gateway
StateDirectoryMode=0700
RuntimeDirectory=sisyphos-gateway
RuntimeDirectoryMode=0750
UMask=0077
Restart=on-failure
RestartSec=3
TimeoutStopSec=20
NoNewPrivileges=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectSystem=strict
ProtectHome=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectKernelLogs=yes
ProtectControlGroups=yes
ProtectClock=yes
ProtectHostname=yes
RestrictSUIDSGID=yes
RestrictNamespaces=yes
RestrictRealtime=yes
LockPersonality=yes
SystemCallArchitectures=native
RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6
CapabilityBoundingSet=

[Install]
WantedBy=multi-user.target
```

Outbound internet stays allowed, because P2's reader needs it. `/mnt/2tb_ssd/gguf_models` stays readable (`ProtectSystem=strict` makes it read-only), which is enough for the monitor's disk check.

- [ ] **Step 6: Write `deploy/systemd/sisyphos-edge.service`**

```ini
[Unit]
Description=Sisyphos edge: nginx with mTLS on :25565 in front of sisyphos-gateway (spec §3)
After=network-online.target sisyphos-gateway.service
Wants=network-online.target

[Service]
Type=forking
PIDFile=/run/sisyphos-edge/edge.pid
RuntimeDirectory=sisyphos-edge
RuntimeDirectoryMode=0755
LogsDirectory=sisyphos-edge
ExecStartPre=/usr/sbin/nginx -t -q -e /var/log/sisyphos-edge/error.log -c /etc/sisyphos/edge/nginx.conf
ExecStart=/usr/sbin/nginx -e /var/log/sisyphos-edge/error.log -c /etc/sisyphos/edge/nginx.conf
ExecReload=/usr/sbin/nginx -e /var/log/sisyphos-edge/error.log -c /etc/sisyphos/edge/nginx.conf -s reload
KillMode=mixed
KillSignal=SIGQUIT
TimeoutStopSec=10
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes
ProtectHome=yes
ProtectSystem=full

[Install]
WantedBy=multi-user.target
```

- [ ] **Step 7: Write `deploy/install-gateway.sh`, then `chmod 0755` it**

```bash
#!/usr/bin/env bash
# Install or upgrade sisyphos-gateway and its nginx edge (spec §13, P1b D1-D4, D9-D10). From the repository:
#   sudo deploy/install-gateway.sh
# Installs only the committed tree (git archive of HEAD) into a new release venv, then switches
# /opt/sisyphos-gateway/current. It never touches the firewall, containers or the 25565 listener:
# the cutover is a separate, explicit step.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PREFIX=/opt/sisyphos-gateway
ETC=/etc/sisyphos
STATE=/var/lib/sisyphos-gateway

step() { printf '\n== %s\n' "$*"; }
die() { printf 'install-gateway: %s\n' "$*" >&2; exit 1; }

read_ip() {  # KEY from deploy/host.env as data, never as shell; must be an IP address
    local value
    value="$(grep -E "^$1=" "$REPO/deploy/host.env" | tail -n 1 | cut -d= -f2- | tr -d '"[:space:]')"
    python3 -c 'import ipaddress, sys; ipaddress.ip_address(sys.argv[1])' "$value" 2>/dev/null \
        || die "$1 in deploy/host.env is not an IP address"
    printf '%s' "$value"
}

[[ $EUID -eq 0 ]] || die "run it with sudo"
[[ -f "$REPO/deploy/host.env" ]] || die "create deploy/host.env from deploy/host.env.example first"
PUBLIC_IP="$(read_ip PUBLIC_IP)"
LAN_IP="$(read_ip LAN_IP)"
GIT=(git -C "$REPO" -c safe.directory="$REPO")
[[ -z "$("${GIT[@]}" status --porcelain -- gateway deploy)" ]] \
    || die "gateway/ or deploy/ has uncommitted changes; install only a reviewed, committed tree"
RELEASE="$("${GIT[@]}" rev-parse --short=12 HEAD)"
SRC="$(mktemp -d)"
trap 'rm -rf "$SRC"' EXIT
git -C "$REPO" -c safe.directory="$REPO" archive HEAD gateway deploy | tar -x -C "$SRC"

step "System user"
if ! id sisyphos >/dev/null 2>&1; then
    useradd --system --user-group --home-dir "$STATE" --no-create-home --shell /usr/sbin/nologin sisyphos
fi

step "Directories and host settings"
install -d -m 0755 "$ETC" "$ETC/edge" "$PREFIX" "$PREFIX/releases"
install -d -m 0700 -o sisyphos -g sisyphos "$STATE"
printf 'PUBLIC_IP=%s\nLAN_IP=%s\n' "$PUBLIC_IP" "$LAN_IP" > "$ETC/host.env.new"
chmod 0600 "$ETC/host.env.new" && mv "$ETC/host.env.new" "$ETC/host.env"
install -m 0644 "$SRC/gateway/capabilities.yaml" "$ETC/capabilities.yaml"

step "Release $RELEASE (locked versions)"
TARGET="$PREFIX/releases/$RELEASE"
if [[ ! -f "$TARGET/.complete" ]]; then
    rm -rf "$TARGET"
    python3 -m venv "$TARGET"
    "$TARGET/bin/pip" install --quiet --require-virtualenv -r "$SRC/gateway/requirements.lock"
    "$TARGET/bin/pip" install --quiet --require-virtualenv --no-deps --no-build-isolation "$SRC/gateway"
    "$TARGET/bin/pip" check
    "$TARGET/bin/python" -c "import sisyphos_gateway.api, sisyphos_gateway.pair, sisyphos_gateway.edge"
    touch "$TARGET/.complete"
fi
PREVIOUS="$(readlink "$PREFIX/current" 2>/dev/null || true)"
ln -sfn "releases/$RELEASE" "$PREFIX/current.new"
mv -T "$PREFIX/current.new" "$PREFIX/current"
ln -sfn "$PREFIX/current/bin/sisyphos-pair" /usr/local/sbin/sisyphos-pair
echo "current -> releases/$RELEASE (previous: ${PREVIOUS:-none})"

step "PKI (created once; a broken PKI stops here)"
"$PREFIX/current/bin/sisyphos-pair" init

step "Edge configuration"
"$PREFIX/current/bin/python" -m sisyphos_gateway.edge --template "$SRC/deploy/edge/nginx.conf.template" \
    --out "$ETC/edge/nginx.conf" \
    --set "USER_LINE=user www-data sisyphos;" \
    --set RUN_DIR=/run/sisyphos-edge \
    --set LOG_DIR=/var/log/sisyphos-edge \
    --set LISTEN=25565 \
    --set GATEWAY_SOCKET=/run/sisyphos-gateway/gateway.sock \
    --set "SERVER_CHAIN=$ETC/pki/server-chain.crt" \
    --set "SERVER_KEY=$ETC/pki/server.key" \
    --set "DEVICE_CA=$ETC/pki/device-ca.crt"
install -d -m 0755 /run/sisyphos-edge /var/log/sisyphos-edge
nginx -t -q -e /var/log/sisyphos-edge/error.log -c "$ETC/edge/nginx.conf"

step "systemd units"
install -m 0644 "$SRC/deploy/systemd/sisyphos-gateway.service" "$SRC/deploy/systemd/sisyphos-edge.service" \
    /etc/systemd/system/
systemctl daemon-reload
if systemctl is-active --quiet sisyphos-gateway; then systemctl restart sisyphos-gateway; fi
if systemctl is-active --quiet sisyphos-edge; then systemctl reload sisyphos-edge; fi

printf '\nInstalled release %s. Rollback: point %s/current at the previous release and restart.\n' \
    "$RELEASE" "$PREFIX"
```

`sisyphos-pair init` reads `/etc/sisyphos/host.env`, which the script has just written from the validated values.

- [ ] **Step 8: Run the tests and the whole suite**

Run: `.venv/bin/pytest -q tests/test_deploy.py && .venv/bin/pytest -q`
Expected: all pass.

- [ ] **Step 9: Commit**

```bash
chmod 0755 deploy/install-gateway.sh
git add gateway/requirements.lock deploy/systemd deploy/install-gateway.sh deploy/host.env.example \
    gateway/tests/test_deploy.py
git commit -m "deploy: locked releases, hardened gateway and edge units, install script"
```

---

### Task 8: Security review before anything runs as root

- [ ] **Step 1:** Run a Sonnet reviewer over `git diff <P1b base>..HEAD`. It checks plan compliance first, then quality. It is read-only and may write probes only in the scratchpad.
- [ ] **Step 2:** Ask Astra for a read-only security review (Codex fork, `sandbox_mode=read-only`). Cover:
  - PKI parameters and extensions;
  - the enrollment listener (token, window, lockout, pin, logging);
  - the privilege drop;
  - nginx header handling per location;
  - socket permissions;
  - the systemd hardening;
  - the install script.
- [ ] **Step 3:** Apply the accepted findings with a fixer subagent. Record each fix under "Amendments" at the end of this plan.
- [ ] **Step 4:** Run the suite three times, scan for secrets, and push the branch.

---

### Task 9: Root install (Kağan, Terminal panel)

> **Amended (night of 2026-12-21):** Kağan granted Claude sudo for the night, so Claude ran Tasks 9-11 itself.

Claude writes `deploy/host.env` from Kağan's public IP. The file is git-ignored; `git status` must not show it. Claude also prepares each command below. Kağan runs them in the Terminal panel and types the sudo password there.

- [ ] **Step 1: Install**

```bash
cd /mnt/2tb_ssd/sisyphos && sudo deploy/install-gateway.sh "$(git rev-parse HEAD)"
```

Expected:
- the steps print in order;
- `sisyphos-pair init` prints `CA özeti (sha256): …`;
- `nginx -t` is quiet;
- the script ends with "Installed."

- [ ] **Step 2: Start the gateway.** This exposes nothing: it listens only on its socket.

```bash
sudo systemctl enable --now sisyphos-gateway
```

- [ ] **Step 3: Claude verifies read-only (D2 in production, Astra review 8)**
  - `systemctl status sisyphos-gateway` is `active`, and the journal has no errors.
  - `stat -c '%U:%G %a' /run/sisyphos-gateway` prints `sisyphos:sisyphos 750`.
  - As `ika`, `curl --unix-socket /run/sisyphos-gateway/gateway.sock http://x/api/v1/hello` fails with permission denied.
  - `ss -ltn | grep -c ':11450 '` prints `0`: no TCP listener.
  - `readlink /opt/sisyphos-gateway/current` names the installed commit.
  - `systemd-analyze security sisyphos-gateway` gives an exposure score. Record the score.

---

### Task 10: Cutover of `:25565` (Kağan)

- [ ] **Step 1: Record the state to roll back to.**

```bash
sudo ufw status numbered
```

`dede-konak` currently has restart policy `unless-stopped`.

- [ ] **Step 2: Free the port.**

```bash
docker update --restart=no dede-konak && docker stop dede-konak
```

- [ ] **Step 3: Open the firewall.**

```bash
sudo ufw allow 25565/tcp comment 'sisyphos edge'
```

```bash
sudo ufw allow from 10.10.10.0/24 to any port 25567 proto tcp comment 'sisyphos pairing (LAN)'
```

- [ ] **Step 4: Start the edge.**

```bash
sudo systemctl enable --now sisyphos-edge
```

- [ ] **Step 5: Claude verifies read-only.**
  - `ss -ltn` shows nginx on `:25565`.
  - `ps -o user,group,cmd -C nginx` shows the master as `root` and the workers as `www-data sisyphos`.
  - `curl -sk https://10.10.10.10:25565/api/v1/hello` returns the `400 No required SSL certificate` page.

**Rollback**, each line its own command:

```bash
sudo systemctl disable --now sisyphos-edge sisyphos-gateway
```

```bash
sudo ufw delete allow 25565/tcp
```

```bash
sudo ufw delete allow from 10.10.10.0/24 to any port 25567 proto tcp
```

```bash
docker update --restart=unless-stopped dede-konak && docker start dede-konak
```

The panel and `:11435` are never touched, so they keep working throughout.

---

### Task 11: Live verification

- [ ] **Step 1: Pair a throwaway device without the phone.**
  - Kağan runs `sudo sisyphos-pair add --name smoke --show-json`. The QR and the one-line JSON appear.
  - Claude reads the JSON from the Terminal panel and feeds it to the client as `ika` on **stdin** (a heredoc), never as an argument:

    ```bash
    /opt/sisyphos-gateway/current/bin/python -m sisyphos_gateway.enroll client --out <scratchpad>/smoke-id
    ```

  - The terminal shows `smoke · anahtar özeti …`. Kağan answers `e`. Expected: "Eşleştirildi."
- [ ] **Step 2: LAN.**

  ```bash
  curl --cacert ca.crt --cert device.crt --key device.key https://10.10.10.10:25565/api/v1/hello
  ```

  Expected: `"device": "smoke"`.
- [ ] **Step 3: Hairpin (spec §15.1).** Run the same request against `https://<PUBLIC_IP>:25565`. Record whether it works. If it does not, the app's endpoint selector uses the LAN address at home, as the spec already plans.
- [ ] **Step 4: WebSocket.**
  - Create a conversation with the smoke certificate, then rename it with `PATCH`, so the log has an event.
  - A Python `websockets` client with the same certificate sends `hello{last_seq:0}` and receives the `conversation.updated` frame.
  - Delete the conversation afterwards.
- [ ] **Step 5: From the internet.** Kağan opens `https://<PUBLIC_IP>:25565/` in the phone's browser over mobile data. Expected: a certificate warning, then nginx's 400 page. This proves the port forward and that nothing is served without a certificate.
- [ ] **Step 6 (optional; Kağan must first confirm AURA is idle): the `on_open` honesty check from the P1a follow-up.**
  - With the router empty, send one message on a small model through the edge.
  - Record the WebSocket order. Expected: `model.state loading`, then `model.loading…`, then `model.state ready`, then `run.status generating`, then `run.delta`.
- [ ] **Step 7: Revoke.** Kağan runs `sudo sisyphos-pair revoke smoke`. Then `/hello` with the smoke certificate returns `403 device_revoked`, and an open WebSocket closes with 4403 within 30 s.
- [ ] **Step 8: Clean up and record.**
  - Delete `<scratchpad>/smoke-id`.
  - Run `sudo sisyphos-pair list` and check that `smoke` is revoked.
  - Write the results under "Live result" at the end of this plan.

---

### Task 12: Documentation

- [ ] **Step 1: Update the spec.**
  - **§3:** replace the diagram's `127.0.0.1:11450` with the unix socket, and name `sisyphos-edge` (D1, D2). Body limits are 1m and 21m.
  - **§4.2:** add `GET /ca` and the pinning order (D5), the 10-minute enrollment certificate and the signer/worker split (D3), and `renew-server` (D9). The enrollment response may take up to 120 s while the owner answers.
  - **§13:** add the installed layout (`/opt/sisyphos-gateway/{releases,current}`, `/etc/sisyphos/{pki,edge,host.env,capabilities.yaml}`), the release model (D10) and the cutover and rollback commands.
  - **§15:** answer open questions 1 (hairpin) and 6 (root: Kağan runs the commands).
- [ ] **Step 2: Close the P1a "P1b follow-ups".**
  - The socket replaces 11450 (D2).
  - `client_max_body_size` is set (D6).
  - devtools devices: devtools refuses the production directory, so none exist there.
  - The `on_open` check is done in Task 11 Step 6, or deferred if AURA was busy.
- [ ] **Step 3:** Run the suite, commit, scan for secrets, push. Then merge to `main` only with Kağan's go-ahead.

---

## Review history

- **2026-12-21, Astra (read-only), plan `623393d`:** architecture approved. Ten findings, all accepted and folded into this version:
  1. a hard enrollment deadline (D3, Tasks 3–4);
  2. `host.env` read as data (D10, Task 7);
  3. the CA signer split from the listener (D3);
  4. atomic, verified PKI creation and `renew-server` (D9);
  5. WebSocket limits and a handshake timeout (D11);
  6. the token never on argv (D8);
  7. the WebSocket test made to produce an event (Task 6);
  8. production socket checks (Tasks 9–10);
  9. one error boundary for CSR parsing (Task 2);
  10. locked, per-release installs with `pip check` (D10).
- **Template checked with `nginx -t`** without root, against the spike certificates. This found the 108-byte `sun_path` limit, now noted in Task 6.

## Amendments (Task 8 reviews)

Sonnet and Astra each reviewed Tasks 1-7 independently and then re-checked the fixes. Fixed in `8c28fdd` (batch A),
`fafdbfd` (batch B) and `ec21549` (batch C):

- **Install script.** Root no longer runs git in the checkout: a `core.fsmonitor` command ran as root under the
  forced `safe.directory`, which a probe confirmed. Every git command runs as the checkout's owner with a clean
  environment. The script installs exactly the named 40-hex commit and refuses to run if it differs from its
  committed copy. The export is unpacked into a root-owned directory and refused if it holds links or special files.
- **Locking and release venv.** The lock moved from world-writable `/run/lock` to `/run/sisyphos-install.lock`.
  `requirements.lock` is hash-pinned (`--only-binary=:all: --require-hashes`), and the package itself is installed
  `--no-deps --no-index`.
- **Staging and rollback.** The edge configuration is rendered and checked with `nginx -t` before anything live
  changes. `host.env.new` is created under umask 077. A rollback bundle (release name, configuration, units,
  logrotate) is replaced only when switching to a different release; it replaces the `*.prev` files.
- **PKI.** `init_pki` and `renew_server_cert` are atomic with fsync, `verify_pki` checks validity dates, and
  `renew-server` can repair the server set. Device names use `fullmatch`.
- **Enrollment.** The worker starts with `-I`, cwd `/` and a minimal environment. Each request has a budget, so a
  slow client cannot hold the one-shot listener. Responses are capped at 64 KiB, and the client checks the returned
  chain against the pinned CA.
- **Signer.** The protocol is a strict state machine. The listener address the worker reports must equal the
  configured enrollment address and port. A deeply nested message is a protocol violation. If the signer sent a
  chain but got no `done` back, it warns that the enrollment state is uncertain and to check with `sisyphos-pair
  list`. The approval prompt flushes type-ahead.
- **nginx.** Every error the edge itself generates is a JSON error. WebSocket and per-IP connection limits are set,
  plus `client_header_timeout`. Logs are rotated.

**Accepted risks:**
- The checkout's owner (`ika`, a sudoer) is root-equivalent; a compromised owner account is out of scope. The script's
  self-check only catches accidental local edits.
- An attacker on the LAN can end a pairing window early with five bad tokens, or keep the one-shot listener busy.
  Pairing is then retried; no secret is exposed.
- A TLS handshake flood against `:25565` before client authentication is limited only by nginx's connection limits.
- There is no `pending` device state. A device whose chain was sent but whose `done` never arrived may be active; the
  signer's warning says to check it.

## Live results (Tasks 9-11, night of 2026-12-21)

- **Install:** `install-gateway.sh e809b7b` ran cleanly; the PKI was created and the CA's sha256 starts `09ce233e`.
  `systemd-analyze security sisyphos-gateway` gives 3.0 (OK).
- **Socket and listener:** the socket directory is `sisyphos:sisyphos 750`. `ika` cannot reach the socket, and
  nothing listens on TCP 11450.
- **Cutover:** `dede-konak` was stopped with restart policy `no`, and ufw allows 25567 from 10.10.10.0/24.
  `sisyphos-edge` listens on 0.0.0.0:25565, with workers running as `www-data:sisyphos`.
- **Edge without a client certificate:** 400 from the LAN and through the public IP (hairpin). TLS 1.2 is refused
  with a protocol alert.
- **Pairing over a real pty:** the payload was shown, the approval question appeared, the chain was signed, and the
  client wrote the key and certificate.
  - A piped (non-tty) stdout delays the QR until exit because of block buffering. This does not affect the
    terminal; follow-up: `flush=True` in `show_qr`.
  - A second `add` while a window is open reports "Eşleştirme dinleyicisi başlamadı." Follow-up: a clearer
    `port_busy` message.
- **Over the LAN and the public IP:**
  - `/hello` returns 200.
  - The edge 404 is JSON `not_found`, and the gateway 404 is JSON.
  - A 2 MiB body is rejected with 413 `too_large`.
  - A PATCH produces `conversation.updated` on the WebSocket.
- **Cold load of muse-fast:**
  - Event order: `queued` → `loading_model` → `model.state loading` → 10 `model.loading` stages →
    `model.state ready` → `generating` → `done`.
  - Timing: the model was ready at 68 s, and the first token came at 69.9 s.
- **Revocation:** `revoke smoke` makes the next request answer 403 `device_revoked`.

## Self-review

- **Spec coverage:**

  | Spec item | Covered by |
  |---|---|
  | §4.1 PKI | Task 2 |
  | §4.2 flow | Tasks 3–4 |
  | §4.3 headers | Tasks 5–6 |
  | §12 sisyphos-pair and Nginx tests | Tasks 2–6 |
  | §13 layout and host steps | Tasks 7, 9, 10 |
  | §15.1 hairpin | Task 11 Step 3 |
  | §15.6 root | D7 |
  | P1a follow-ups | Task 12 Step 2 |

- **Revocation and identity (§4.2 iptal, §4.3):**
  - Revocation is already implemented in the gateway (P1a). It is exercised live in Task 11 Step 7.
  - The gateway's checks need no changes: `X-Client-Verify == SUCCESS`, fingerprint lookup, 401 and 403.
- **Out of scope here:**
  - SearXNG (P2) and the Android side of pairing (P3).
  - Server-certificate renewal. It expires in two years; noted for later.
