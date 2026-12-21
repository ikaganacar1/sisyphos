"""Register a throwaway device without the PKI, for local smoke tests only.

Usage: python -m sisyphos_gateway.devtools <state_dir> <name> [--allow-production]

Never run this against the production state directory: the device it creates is
only protected by the loopback-only bind, not by a CA-signed certificate.
"""

import os
import re
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import quote

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from .store import Store

PRODUCTION_STATE_DIR = Path("/var/lib/sisyphos-gateway")  # the default in Settings.from_env
NAME_PATTERN = re.compile(r"^[a-z0-9][a-z0-9-]{0,31}$")


def main(argv: list[str] | None = None, allow_production: bool = False) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    if "--allow-production" in args:
        args.remove("--allow-production")
        allow_production = True
    if len(args) != 2:
        print(__doc__)
        return 2
    state_dir, name = Path(args[0]), args[1]
    if not NAME_PATTERN.fullmatch(name):
        print("Invalid device name: use lowercase letters, digits and '-', 1-32 characters.", file=sys.stderr)
        return 2
    production = PRODUCTION_STATE_DIR
    if state_dir.resolve() == production.resolve() and not allow_production:
        print(f"Refusing to register a dev device in the production state directory {production}; "
              "pass --allow-production to override.", file=sys.stderr)
        return 2
    state_dir.mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
    now = datetime.now(timezone.utc)
    certificate = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
                   .public_key(key.public_key()).serial_number(x509.random_serial_number())
                   .not_valid_before(now - timedelta(minutes=1)).not_valid_after(now + timedelta(days=1))
                   .sign(key, hashes.SHA256()))
    pem = certificate.public_bytes(serialization.Encoding.PEM).decode()
    store = Store(state_dir / "gateway.sqlite")
    store.add_device(name, certificate.fingerprint(hashes.SHA256()).hex(), format(certificate.serial_number, "x"))
    store.close()
    header_file = state_dir / f"dev-{name}.header"
    descriptor = os.open(header_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(descriptor, "w") as handle:
        handle.write(quote(pem, safe=""))
    os.chmod(header_file, 0o600)  # also when the file already existed with looser permissions
    print(f'curl -s -H "X-Client-Verify: SUCCESS" -H "X-Client-Cert: $(cat {header_file})" '
          f"http://127.0.0.1:11450/api/v1/hello")
    print(f"Note: dev device '{name}' stays valid until it is revoked.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
