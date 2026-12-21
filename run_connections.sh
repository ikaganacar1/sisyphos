set -e
export LLAMA_ADMIN_STATE=$(mktemp -d)
py=/opt/llama-swap-admin/venv/bin/python
$py -m uvicorn app:app --port 18435 --log-level error > "$LLAMA_ADMIN_STATE/log" 2>&1 &
pid=$!
trap 'kill $pid 2>/dev/null || true; wait $pid || true; tail -4 "$LLAMA_ADMIN_STATE/log"' EXIT
sleep 1
$py /mnt/2tb_ssd/gguf_models/llama-swap-migration/test_connections.py
