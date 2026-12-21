"""Run a standalone GPU smoke test and record the exact working vLLM command."""
import argparse
import json
import os
import signal
import socket
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path("/mnt/2tb_ssd/gguf_models")
MODEL = ROOT / "Qwen3.8-27B-INT8-W8A16-MTP"
VLLM = "/home/ika/vllm_/venv/bin/vllm"
ALIAS = "qwen3.8-27b"
MODEL_FLAGS = {"--model", "--model-url", "--hf-repo", "--hf-file", "-m", "-hf"}
ENV = [
    "HF_HUB_OFFLINE=1", "CUDA_VISIBLE_DEVICES=0,1",
    "NCCL_P2P_DISABLE=1",
    "LD_PRELOAD=/usr/lib/x86_64-linux-gnu/libstdc++.so.6",
]
BASE = [
    VLLM, "serve", str(MODEL), "--served-model-name", ALIAS,
    "--tensor-parallel-size", "2", "--dtype", "bfloat16",
    "--gpu-memory-utilization", "0.92", "--reasoning-parser", "qwen3",
    "--tool-call-parser", "qwen3_coder", "--enable-auto-tool-choice",
    "--enable-prompt-tokens-details", "--enable-per-request-metrics",
    "--disable-custom-all-reduce",
    "--disable-prefix-caching",
    "--max-num-seqs", "1", "--max-num-batched-tokens", "8192",
    "--speculative-config", '{"method":"mtp","num_speculative_tokens":3}',
]


def usable_live_model(row):
    return any(arg in MODEL_FLAGS for arg in row["status"]["args"][1:])


def nvidia(query):
    return subprocess.check_output(
        ["nvidia-smi", query, "--format=csv,noheader,nounits"], text=True
    ).strip()


def snapshot():
    return {
        "gpus": nvidia("--query-gpu=index,name,compute_cap,memory.used,memory.total"),
        "processes": nvidia("--query-compute-apps=gpu_uuid,pid,used_gpu_memory"),
    }


def required_weights(model):
    manifest = json.loads((model / "model.safetensors.index.json").read_text())
    names = sorted(set(manifest["weight_map"].values()))
    if not names or any(Path(name).name != name or not name.endswith(".safetensors") for name in names):
        raise ValueError("Invalid safetensors shard names.")
    return [model / name for name in names]


def tensor_workers(group):
    processes = []
    for line in nvidia("--query-compute-apps=gpu_uuid,pid,used_gpu_memory").splitlines():
        uuid, pid, memory = (part.strip() for part in line.split(","))
        try:
            if os.getpgid(int(pid)) == group:
                processes.append({"gpu_uuid": uuid, "pid": int(pid), "memory_mib": int(memory)})
        except (ProcessLookupError, ValueError):
            continue
    devices = nvidia("--query-gpu=uuid").splitlines()
    if {row["gpu_uuid"] for row in processes} != set(devices):
        raise RuntimeError(f"TP2 did not allocate across both GPUs: {processes}")
    return processes


def chat(base, timeout=180):
    payload = {
        "model": ALIAS, "max_tokens": 256, "temperature": 0,
        "chat_template_kwargs": {"enable_thinking": True},
        "messages": [{"role": "user", "content": "Calculate 17 times 19. Give the result."}],
    }
    req = urllib.request.Request(
        base + "/v1/chat/completions", json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"},
    )
    start = time.monotonic()
    with urllib.request.urlopen(req, timeout=timeout) as response:
        result = json.load(response)
    elapsed = time.monotonic() - start
    message = result["choices"][0]["message"]
    reasoning = message.get("reasoning") or message.get("reasoning_content")
    content = message.get("content") or ""
    if not reasoning or "323" not in content:
        raise RuntimeError("Completion did not contain separate reasoning and the expected answer.")
    tokens = result["usage"]["completion_tokens"]
    return {"seconds": round(elapsed, 3), "completion_tokens": tokens,
            "tokens_per_second": round(tokens / elapsed, 2), "reasoning": reasoning,
            "answer": content}


def stop(proc):
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(proc.pid, sig)
        except ProcessLookupError:
            break
        end = time.monotonic() + (30 if sig == signal.SIGTERM else 5)
        while time.monotonic() < end:
            proc.poll()
            try:
                os.killpg(proc.pid, 0)
            except ProcessLookupError:
                return
            time.sleep(0.25)
    proc.wait(timeout=5)


def wait_for_cleanup(baseline):
    before = set(baseline["processes"].splitlines())
    gpu_memory = [int(row.split(",")[-2]) for row in baseline["gpus"].splitlines()]
    for _ in range(20):
        after = snapshot()
        current = [int(row.split(",")[-2]) for row in after["gpus"].splitlines()]
        if (not (set(after["processes"].splitlines()) - before)
                and len(current) == len(gpu_memory)
                and all(now <= previous + 64 for now, previous in zip(current, gpu_memory))):
            return after
        time.sleep(1)
    raise RuntimeError(f"GPU state did not return to the pre-test baseline: {after}")


def launch(argv, env, log, timeout):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    with log.open("w") as output:
        proc = subprocess.Popen(
            [*argv, "--host", "127.0.0.1", "--port", str(port)],
            env={**os.environ, **dict(item.split("=", 1) for item in env)},
            start_new_session=True, stdout=output, stderr=subprocess.STDOUT,
        )
        try:
            end = time.monotonic() + timeout
            while proc.poll() is None and time.monotonic() < end:
                try:
                    with urllib.request.urlopen(base + "/health", timeout=2) as response:
                        if response.status == 200:
                            break
                except (OSError, urllib.error.URLError):
                    pass
                time.sleep(2)
            else:
                return None
            inference = chat(base)
            return inference, snapshot(), tensor_workers(proc.pid)
        finally:
            stop(proc)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--timeout", type=int, default=900)
    parser.add_argument("--env", action="append", default=[])
    parser.add_argument("extra", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    baseline = snapshot()
    if len(baseline["gpus"].splitlines()) != 2 or any(
        "RTX 3090" not in row or ", 8.6," not in row for row in baseline["gpus"].splitlines()
    ):
        raise SystemExit(f"Expected two RTX 3090 SM86 GPUs: {baseline}")
    try:
        weights = required_weights(MODEL)
    except (OSError, KeyError, TypeError, ValueError) as error:
        raise SystemExit(f"Could not read the safetensors index: {error}") from error
    missing = [path.name for path in weights if not path.is_file() or path.stat().st_size == 0]
    if missing:
        raise SystemExit("Missing safetensors shards: " + ", ".join(missing))
    env = ENV + args.env
    extra = args.extra[1:] if args.extra[:1] == ["--"] else args.extra
    records = []
    for backend in ("FLASHINFER", "FLASH_ATTN"):
        choices = [("fp8", 262144), ("auto", 262144), ("auto", 131072), ("auto", 65536)]
        if backend == "FLASH_ATTN" and records and records[-1]["failure"] == "memory":
            choices = [("auto", 262144), ("auto", 131072), ("auto", 65536)]
        for kv, context in choices:
            argv = [*BASE, "--attention-backend", backend, "--kv-cache-dtype", kv,
                    "--max-model-len", str(context), *extra]
            log = args.output.with_name(f"{args.output.stem}-{backend}-{kv}-{context}.log")
            print(f"Testing {backend} / {kv} / {context} → {log}", flush=True)
            try:
                result = launch(argv, env, log, args.timeout)
            finally:
                after = wait_for_cleanup(baseline)
            if result is not None:
                inference, loaded, workers = result
                verified = {"argv": argv, "env": env, "test": inference,
                            "gpu_baseline": baseline, "gpu_loaded": loaded, "gpu_after": after,
                            "tensor_workers": workers, "fallbacks": records}
                with args.output.open("x") as file:
                    json.dump(verified, file, indent=2)
                print(json.dumps(verified, indent=2))
                return
            tail = log.read_text(errors="replace")[-30000:].lower()
            memory = any(word in tail for word in (
                "out of memory", "kv cache memory", "maximum model length",
                "available kv cache", "free memory on device", "cudamalloc",
            ))
            backend_error = any(word in tail for word in (
                "attention backend", "compute capability", "flashinfer is not", "no module named 'flashinfer'",
            ))
            failure = "memory" if memory else "backend" if backend_error else "other"
            records.append({"backend": backend, "kv": kv, "context": context,
                            "failure": failure, "log": str(log)})
            if failure == "backend" and kv == "auto":
                break
            if failure == "other":
                raise SystemExit(f"Startup failed for a reason requiring diagnosis. Inspect {log}.")
    raise SystemExit("All applicable vLLM configurations failed. Inspect the startup logs.")


if __name__ == "__main__":
    main()
