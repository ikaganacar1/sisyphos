#!/usr/bin/env bash
# Regenerate <part>/requirements.lock from the tested dev venv <part>/.venv: exact versions plus wheel hashes (P1b D10).
# Run as the developer, never as root:  deploy/make-lock.sh [gateway|speech]
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
PART="${1:-gateway}"
INDEX=()
TOOLS='pip|pytest|iniconfig|pluggy|pygments'  # in the dev venv only
case "$PART" in
    gateway) TOOLS+='|packaging' ;;
    speech) INDEX=(--extra-index-url https://download.pytorch.org/whl/cpu) ;;  # torch without a gigabyte of CUDA
    *) echo "make-lock: gateway or speech" >&2; exit 1 ;;
esac
VENV="$REPO/$PART/.venv"
[[ $EUID -ne 0 ]] || { echo "make-lock: run as the developer, not root" >&2; exit 1; }
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
"$VENV/bin/pip" freeze --all --exclude-editable \
    | grep -viE "^($TOOLS)==" > "$WORK/pins.txt"
"$VENV/bin/pip" download --quiet --only-binary=:all: --no-deps "${INDEX[@]}" -r "$WORK/pins.txt" -d "$WORK/wheels"
"$VENV/bin/python" -I - "$WORK/pins.txt" "$WORK/wheels" "${INDEX[@]}" > "$WORK/requirements.lock" <<'PY'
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
if sys.argv[3:]:
    print(*sys.argv[3:])
for pin in sorted(pins, key=str.lower):
    name = pin.split("==")[0]
    digests = sorted(hashlib.sha256(path.read_bytes()).hexdigest() for path in files[norm(name)])
    print(pin, *(f"--hash=sha256:{digest}" for digest in digests))
PY
mv "$WORK/requirements.lock" "$REPO/$PART/requirements.lock"
echo "wrote $PART/requirements.lock"
