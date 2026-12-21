"""Register a throwaway device without the PKI, for local smoke tests only.

Usage: python -m sisyphos_gateway.devtools <state_dir> <name>

Never run this against the production state directory: the device it creates is
only protected by the loopback-only bind, not by a CA-signed certificate.
"""

import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import quote

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

from .store import Store


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 2:
        print(__doc__)
        return 2
    state_dir, name = Path(args[0]), args[1]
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
    header_file.write_text(quote(pem, safe=""))
    print(f'curl -s -H "X-Client-Verify: SUCCESS" -H "X-Client-Cert: $(cat {header_file})" '
          f"http://127.0.0.1:11450/api/v1/hello")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
