#!/usr/bin/env bash
# Open 100 live feeds on a scratch copy of the panel (port 18435, scratch state) and check that the other
# endpoints still answer. Works from any directory; uses the installed panel's venv.
set -e
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
export LLAMA_ADMIN_STATE=$(mktemp -d)
py=/opt/llama-swap-admin/venv/bin/python
$py -m uvicorn app:app --app-dir "$here/admin" --port 18435 --log-level error > "$LLAMA_ADMIN_STATE/log" 2>&1 &
pid=$!
trap 'kill $pid 2>/dev/null || true; wait $pid || true; tail -4 "$LLAMA_ADMIN_STATE/log"' EXIT
sleep 1
$py "$here/test_connections.py"
