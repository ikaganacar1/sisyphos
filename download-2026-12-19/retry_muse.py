"""Finish the two pinned downloads, test vLLM variants, and publish them through Sisyphos."""
import json
from pathlib import Path
import shlex
import subprocess
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path("/mnt/2tb_ssd/gguf_models")
LOG = Path(__file__).resolve().parent
RUNTIME = Path("/mnt/2tb_ssd/vllm-newmodels")
VLLM = RUNTIME / "venv/bin/vllm"
PYTHON = RUNTIME / "venv/bin/python"
PANEL = "http://127.0.0.1:11435"
ROUTER = "http://127.0.0.1:11345"
CONNECTION = {"Content-Type": "application/json", "X-Llama-Swap-Admin": "1"}
MODELS = {
    "muse-glimmer-1.5-30b": {
        "repo": "meta-models/Muse-Glimmer-1.5-30B-NVFP4",
        "revision": "10be8b0abc62ea899ac715f7d9ad29517b203604",
        "folder": "Muse-Glimmer-1.5-30B-NVFP4",
        "session": "muse15-download",
        "parser": "muse_glimmer",
    },
    "qwen4-35b-a3b": {
        "repo": "Ar4ikov/Qwen4-35B-A3B-AWQ-INT4-W4A16-ASYM-DenseW8",
        "revision": "30b9e69736685833fdc0326d0f4a95fe0015d9c9",
        "folder": "Qwen4-35B-A3B-AWQ-INT4-DenseW8",
        "session": "qwen4-download",
        "parser": "qwen4",
    },
}


def report(message):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), message, flush=True)


def request(base, path, body=None, method=None, timeout=10):
    req = Request(base + path, headers=CONNECTION, method=method,
                  data=None if body is None else json.dumps(body).encode())
    with urlopen(req, timeout=timeout) as response:
        return json.load(response)


def screen_active(name):
    output = subprocess.run(["screen", "-ls"], text=True, capture_output=True).stdout
    return any("." + name + "\t" in line and "(Dead" not in line for line in output.splitlines())


def weight_manifest(model):
    with urlopen("https://huggingface.co/api/models/" + model["repo"] +
                 "/revision/" + model["revision"] + "?blobs=true", timeout=30) as response:
        data = json.load(response)
    assert data["sha"] == model["revision"]
    return {file["rfilename"]: file["size"] for file in data["siblings"]
            if file["rfilename"].endswith(".safetensors")}


def files_ready(model):
    folder = ROOT / model["folder"]
    return all((folder / name).is_file() and (folder / name).stat().st_size == length
               for name, length in model["weights"].items())


def wait_idle():
    while True:
        with urlopen(PANEL + "/api/inflight", timeout=5) as response:
            snapshot = json.loads(response.readline().decode()[5:])
        if not snapshot.get("requests"):
            return
        time.sleep(15)


def patch_muse():
    target = RUNTIME / "venv/lib/python3.13/site-packages/vllm/model_executor/models/muse_glimmer.py"
    marker = RUNTIME / "muse-patch-applied"
    patch = RUNTIME / "muse-glimmer-1.5.patch"
    if marker.exists():
        return
    subprocess.run(["patch", "--dry-run", str(target), str(patch)], check=True, timeout=30)
    subprocess.run(["patch", "--forward", str(target), str(patch)], check=True, timeout=30)
    subprocess.run([str(PYTHON), "-m", "py_compile", str(target)], check=True, timeout=30)
    marker.write_text("vllm-project/vllm PR 75696, head 9a768a06047ee64ea7c9b8598d4f3c67e3174162\n")
    report("Muse 1.5 upstream draft patch applied to isolated nightly.")


def model_entry(alias, model, tp, context, utilization, offload=0):
    args = [str(VLLM), "serve", str(ROOT / model["folder"]), "--served-model-name", alias,
            "--tensor-parallel-size", str(tp), "--dtype", "bfloat16",
            "--max-model-len", str(context), "--kv-cache-dtype", "auto",
            "--gpu-memory-utilization", str(utilization), "--language-model-only",
            "--max-num-seqs", "1", "--max-num-batched-tokens", "1024",
            "--enforce-eager", "--disable-custom-all-reduce", "--trust-remote-code",
            "--reasoning-parser", model["parser"], "--enable-auto-tool-choice",
            "--tool-call-parser", model["parser"]]
    if model["parser"] == "qwen4":
        args += ["--engram-config", '{"disk_offload":true}', "--mamba-ssm-cache-dtype", "bfloat16"]
    args += ["--default-chat-template-kwargs", '{"reasoning_effort":"low"}']
    if offload:
        args += ["--cpu-offload-gb", str(offload)]
    args += ["--host", "127.0.0.1", "--port", "${PORT}"]
    return {"cmd": shlex.join(args), "env": [
        "HF_HUB_OFFLINE=1", "CUDA_VISIBLE_DEVICES=" + ("1" if tp == 1 else "0,1"),
        "NCCL_P2P_DISABLE=1", "LD_PRELOAD=/usr/lib/x86_64-linux-gnu/libstdc++.so.6",
    ], "description": f"{model['repo']} · TP{tp} · Text mode · {context} tokens"}


def publish(alias, entry, previous=None):
    wait_idle()
    for _ in range(5):
        current = request(PANEL, "/api/config")
        found = next((m for m in current["models"] if m["name"] == alias), None)
        if previous is None and found is not None:
            raise RuntimeError(f"{alias} already exists; preserving current configuration")
        if previous is not None:
            if found is None or found["cmd"] != previous["cmd"]:
                raise RuntimeError(f"{alias} changed during testing")
        payload = {"name": alias, "yaml": json.dumps(entry)}
        if found:
            payload["old"] = alias
        try:
            result = request(PANEL, "/api/config",
                             {"revision": current["revision"], "action": "model_yaml", "payload": payload},
                             "PUT", timeout=25)
            assert any(m["name"] == alias and m["cmd"] == entry["cmd"] for m in result["models"])
            return
        except HTTPError as error:
            if error.code != 409:
                raise
    raise RuntimeError("Panel config changed repeatedly")


def remove_failed(alias, entry):
    wait_idle()
    current = request(PANEL, "/api/config")
    found = next((m for m in current["models"] if m["name"] == alias), None)
    if not found or found["cmd"] != entry["cmd"]:
        return
    request(PANEL, "/api/config",
            {"revision": current["revision"], "action": "delete", "payload": {"old": alias}},
            "PUT", timeout=25)


def model_log(alias, attempt):
    path = LOG / f"{alias}-attempt{attempt}.log"
    with path.open("w") as output:
        subprocess.run(["curl", "-sN", "--max-time", "3",
                        PANEL + "/api/logs?stream=model&model=" + alias],
                       stdout=output, stderr=subprocess.STDOUT, timeout=6)
    return path


def wait_published(alias):
    for _ in range(70):
        models = request(ROUTER, "/v1/models")["data"]
        if any(m["id"] == alias for m in models):
            time.sleep(2)
            return
        time.sleep(1)
    raise RuntimeError("Router has not published " + alias)


def test(alias, tp):
    wait_published(alias)
    started = time.monotonic()
    result = request(PANEL, "/v1/chat/completions", {
        "model": alias, "messages": [{"role": "user", "content": "What is 2 plus 3? Answer with the number."}],
        "temperature": 0, "max_tokens": 512,
    }, timeout=600)
    answer = result["choices"][0]["message"].get("content") or ""
    report(f"answer={answer[:100]!r}, tokens={result.get('usage')}")
    assert "5" in answer, "No valid answer"
    assert result["usage"]["completion_tokens"] > 0
    gpu_state = subprocess.check_output(
        ["nvidia-smi", "--query-compute-apps=gpu_uuid,pid,used_memory,name", "--format=csv,noheader"],
        text=True)
    devices = subprocess.check_output(["nvidia-smi", "--query-gpu=uuid", "--format=csv,noheader"],
                                      text=True).splitlines()
    router_pids = set(Path("/sys/fs/cgroup/system.slice/llama-swap.service/cgroup.procs").read_text().split())
    allocated = {line.split(",")[0].strip() for line in gpu_state.splitlines()
                 if line.split(",")[1].strip() in router_pids}
    expected = set(devices if tp == 2 else [devices[1]])
    assert allocated == expected, f"Expected GPUs {expected}, observed {allocated}"
    report(f"{alias} HTTP 200, {time.monotonic()-started:.1f}s, TP{tp}")
    report(gpu_state)
    request(PANEL, "/api/models/unload", {"model": alias}, timeout=120)


def configure(name, model):
    # Start with TP2; the single-GPU variant uses the cooler, display-free GPU1.
    for tp in (2, 1):
        alias = f"{name}-tp{tp}"
        variants = [(16384, 0.88, 0), (4096, 0.88, 0)] if tp == 2 else [
            (4096, 0.97, 0), (2048, 0.97, 0)]
        if tp == 1 and model["parser"] == "qwen4":
            variants.append((4096, 0.96, 2))
        previous = None
        for attempt, (context, utilization, offload) in enumerate(variants, 1):
            entry = model_entry(alias, model, tp, context, utilization, offload)
            report(f"Testing {alias}: context={context}, memory={utilization}, cpu_offload={offload}")
            publish(alias, entry, previous)
            previous = entry
            try:
                test(alias, tp)
                report(f"READY {alias}")
                break
            except (OSError, AssertionError, RuntimeError, ValueError) as error:
                report(f"{alias}: {error}; see {model_log(alias, attempt)}")
                # A failed inference is already closed. Give the native router a chance to stop the engine.
                try:
                    request(PANEL, "/api/models/unload", {"model": alias}, timeout=120)
                except (OSError, ValueError) as cleanup:
                    report(f"Unload: {cleanup}")
        else:
            remove_failed(alias, previous)
            report(f"FAILED {alias}; attempted configurations saved in logs")


def main():
    for model in MODELS.values():
        model["weights"] = weight_manifest(model)
        assert model["weights"]
    while screen_active("vllm-newmodels-install"):
        time.sleep(30)
    subprocess.run([str(PYTHON), "-c",
                    "import torch, vllm; assert torch.cuda.is_available(); print(vllm.__version__, torch.version.cuda)"],
                   check=True, timeout=90)
    pending = dict(MODELS)
    while pending:
        for name, model in list(pending.items()):
            if screen_active(model["session"]):
                continue
            del pending[name]
            if not files_ready(model):
                report(f"FAILED download {name}; inspect download screen log")
                continue
            try:
                if model["parser"] == "muse_glimmer":
                    patch_muse()
                configure(name, model)
            except (OSError, ValueError, AssertionError, RuntimeError, subprocess.SubprocessError) as error:
                report(f"FAILED setup {name}: {error}")
        if pending:
            time.sleep(30)
    report("All download/setup jobs finished.")


if __name__ == "__main__":
    configure("muse-glimmer-1.5-30b", MODELS["muse-glimmer-1.5-30b"])
