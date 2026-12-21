"""Verify a cold vLLM start, exclusive swap and VRAM cleanup after router cutover."""
import json
import sys
import urllib.request

from verify_vllm import ALIAS, chat, snapshot, usable_live_model, wait_for_cleanup

BASE = "http://127.0.0.1:11345"
EMBEDDING = "embedding-gemma2"


def get(path, data=None, method=None):
    req = urllib.request.Request(
        BASE + path, data=json.dumps(data).encode() if data is not None else None,
        headers={"Content-Type": "application/json"}, method=method,
    )
    with urllib.request.urlopen(req, timeout=320) as response:
        return response.read()


def listed_ids():
    return {row["id"] for row in json.loads(get("/v1/models"))["data"]}


def running_ids():
    return {row["model"] for row in json.loads(get("/running"))["running"]}


def main():
    previous = json.load(sys.stdin)["data"]
    expected = {row["id"] for row in previous if usable_live_model(row)}
    if missing := (expected | {ALIAS}) - listed_ids():
        raise RuntimeError(f"Missing catalog entries: {sorted(missing)}")
    baseline = snapshot()
    print("GPU baseline", baseline, flush=True)
    try:
        result = chat(BASE, timeout=360)
        print("Cold vLLM completion", result, flush=True)
        if running_ids() != {ALIAS}:
            raise RuntimeError("Expected exactly one running vLLM model.")
        embeddings = json.loads(get("/v1/embeddings", {"model": EMBEDDING, "input": "Router verification"}))
        if not embeddings["data"][0]["embedding"] or running_ids() != {EMBEDDING}:
            raise RuntimeError("Expected only the old embedding model following the swap.")
        print("After automatic vLLM → llama-server swap", wait_for_cleanup(baseline), flush=True)
        get(f"/api/models/unload/{EMBEDDING}", method="POST")
        print("Second vLLM completion", chat(BASE, timeout=360), flush=True)
    finally:
        get("/api/models/unload", method="POST")
        print("After explicit unload", wait_for_cleanup(baseline), flush=True)
        if running_ids():
            raise RuntimeError(f"Router still reports loaded models: {running_ids()}")


if __name__ == "__main__":
    main()
