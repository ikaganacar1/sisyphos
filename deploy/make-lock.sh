#!/usr/bin/env bash
# Regenerate gateway/requirements.lock from the tested dev venv: exact versions plus wheel hashes (P1b D10).
# Run as the developer, never as root:  deploy/make-lock.sh
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
VENV="$REPO/gateway/.venv"
[[ $EUID -ne 0 ]] || { echo "make-lock: run as the developer, not root" >&2; exit 1; }
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
"$VENV/bin/pip" freeze --all --exclude-editable \
    | grep -viE '^(pip|pytest|iniconfig|pluggy|pygments|packaging)==' > "$WORK/pins.txt"
"$VENV/bin/pip" download --quiet --only-binary=:all: --no-deps -r "$WORK/pins.txt" -d "$WORK/wheels"
"$VENV/bin/python" -I - "$WORK/pins.txt" "$WORK/wheels" > "$WORK/requirements.lock" <<'EOF'
import hashlib
import re
import sys
from pathlib import Path

pins, wheels = Path(sys.argv[1]).read_text().split(), Path(sys.argv[2])


def norm(name: str) -> str:
    return re.sub(r"[-_.]+", "_", name).lower()


files: dict[str, list[Path]] = {}
for wheel in wheels.glob("*.whl"):
    files.setdefault(norm(wheel.name.split("-")[0]), []).append(wheel)
for pin in sorted(pins, key=str.lower):
    name = pin.split("==")[0]
    digests = sorted(hashlib.sha256(path.read_bytes()).hexdigest() for path in files[norm(name)])
    print(pin, *(f"--hash=sha256:{digest}" for digest in digests))
EOF
mv "$WORK/requirements.lock" "$REPO/gateway/requirements.lock"
echo "wrote gateway/requirements.lock"
