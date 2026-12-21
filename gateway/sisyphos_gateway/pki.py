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
