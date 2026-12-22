import asyncio
import json
import os
import re
import shutil
import sys
import time
from contextlib import closing, suppress
from pathlib import Path, PurePosixPath
from urllib.parse import urlsplit
from uuid import uuid4

REPO = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,95}/[A-Za-z0-9][A-Za-z0-9_.-]{0,95}")
SHARD = re.compile(r"(.+)-(\d{5})-of-(\d{5})\.gguf$", re.IGNORECASE)


def file_size(path):
    try:
        return path.stat().st_size if path.is_file() else 0
    except FileNotFoundError:
        return 0


def remove_incomplete(dest, root):
    """Delete huggingface_hub's *.incomplete leftovers under one download target.

    Stays inside that target and never follows a link: a link named *.incomplete
    is removed itself, what it points to is left alone.
    """
    try:
        if dest.is_symlink() or not dest.is_dir() or not dest.resolve().is_relative_to(root.resolve()):
            return
    except OSError:
        return
    for folder, _, files in os.walk(dest, followlinks=False):
        for name in files:
            if name.endswith(".incomplete"):
                with suppress(OSError):
                    os.unlink(os.path.join(folder, name))


def target_of(root, repo, revision):
    if not REPO.fullmatch(repo) or not re.fullmatch(r"[a-f0-9]{40}", revision):
        return None
    owner, name = repo.split("/")
    return root / f"{owner}--{name}" / revision


def normalize_repo(repo):
    if repo.startswith(("https://", "http://")):
        url = urlsplit(repo)
        if url.netloc != "huggingface.co":
            raise ValueError("Bir Hugging Face model bağlantısı girin.")
        repo = "/".join(url.path.strip("/").split("/")[:2])
    if not REPO.fullmatch(repo):
        raise ValueError("Repo adını kurum/model biçiminde girin.")
    return repo


def search_models(query, backend):
    from huggingface_hub import HfApi

    filters = {"llama-server": "gguf", "vllm": "safetensors"}
    if backend not in filters or not 2 <= len(query) <= 100:
        raise ValueError("Arama için 2–100 karakter ve geçerli bir backend seçin.")
    matches = HfApi(endpoint="https://huggingface.co").list_models(
        search=query, filter=filters[backend], sort="downloads", limit=8, token=False
    )
    return [{"repo": item.id, "downloads": item.downloads, "gated": bool(item.gated),
             "task": item.pipeline_tag} for item in matches]


def inspect_repo(repo, revision):
    from huggingface_hub import HfApi

    repo = normalize_repo(repo)
    info = HfApi(endpoint="https://huggingface.co").model_info(
        repo, revision=revision or None, files_metadata=True, timeout=25, token=False
    )
    return {"repo": info.id, "revision": info.sha,
            "files": [{"path": f.rfilename, "bytes": f.size or 0} for f in info.siblings]}


def select_files(catalog, backend, filename):
    entries = catalog["files"]
    if backend == "llama-server":
        paths = [entry["path"] for entry in entries]
        if filename not in paths or not filename.lower().endswith(".gguf"):
            raise ValueError("Repodan bir GGUF dosyası seçin.")
        if match := SHARD.fullmatch(filename):
            stem, _, count = match.groups()
            selected = [f"{stem}-{part:05d}-of-{count}.gguf" for part in range(1, int(count) + 1)]
            if not all(path in paths for path in selected):
                raise ValueError("GGUF parçalarından bazıları eksik.")
        else:
            selected = [filename]
        files = [entry for entry in entries if entry["path"] in selected]
        launch_path = selected[0]
    elif backend == "vllm":
        if not any(entry["path"] == "config.json" for entry in entries) or not any(
            entry["path"].endswith(".safetensors") for entry in entries
        ):
            raise ValueError("Safetensors ağırlıkları ve config.json gerekli.")
        files = [entry for entry in entries if not entry["path"].lower().endswith(".gguf")]
        launch_path = None
    else:
        raise ValueError("Bilinmeyen model backend'i.")
    for file in files:
        path = PurePosixPath(file["path"])
        if path.is_absolute() or ".." in path.parts or any(c in file["path"] for c in "*?["):
            raise ValueError(f"Desteklenmeyen dosya yolu: {file['path']}")
    return files, launch_path


class Downloads:
    def __init__(self, storage, root, state_dir):
        self.storage = storage
        self.root = root
        self.state_dir = state_dir
        self.process = None
        self.task = None
        self.active_id = None
        self.lock = asyncio.Lock()
        for job in self.list():
            if job["status"] in {"queued", "running"}:
                self.update({**job, "status": "interrupted"})
                # The old process died without cleaning up after itself.
                if dest := target_of(self.root, job.get("repo", ""), job.get("revision", "")):
                    remove_incomplete(dest, self.root)

    def update(self, job):
        with closing(self.storage.connect()) as db, db:
            db.execute("INSERT OR REPLACE INTO downloads VALUES (?, ?)",
                       (job["id"], json.dumps(job)))

    def list(self):
        with closing(self.storage.connect()) as db:
            return [json.loads(row[0]) for row in db.execute(
                "SELECT payload FROM downloads ORDER BY rowid DESC LIMIT 30"
            )]

    async def start(self, catalog, backend, filename):
        async with self.lock:
            if self.task and not self.task.done():
                raise ValueError("Bir model indirmesi zaten devam ediyor.")
            files, gguf = select_files(catalog, backend, filename)
            repo = catalog["repo"]
            if not REPO.fullmatch(repo):
                raise ValueError("Hugging Face repo adı geçersiz.")
            owner, name = repo.split("/")
            if not re.fullmatch(r"[a-f0-9]{40}", catalog["revision"]):
                raise ValueError("Repo sürümü doğrulanamadı.")
            dest = self.root / f"{owner}--{name}" / catalog["revision"]
            if not dest.resolve().is_relative_to(self.root.resolve()):
                raise ValueError("Hedef model klasörü geçersiz.")
            size = sum(file["bytes"] for file in files)
            completed = sum(file_size(dest / f["path"]) for f in files)
            if shutil.disk_usage(self.root).free < max(0, size - completed):
                raise ValueError("Bu indirme için disk alanı yetersiz.")
            job = {"id": uuid4().hex, "repo": repo, "revision": catalog["revision"],
                   "backend": backend, "file": filename, "path": str(dest / gguf if gguf else dest),
                   "status": "queued", "bytes": size, "downloaded": completed, "started": int(time.time())}
            self.update(job)
            self.active_id = job["id"]
            self.task = asyncio.create_task(self.run(job, dest, files))
            return job.copy()

    async def run(self, job, dest, files):
        log_path = self.state_dir / f"hf-{job['id']}.log"
        try:
            dest.parent.mkdir(exist_ok=True)
            dest.parent.chmod(0o755)
            dest.mkdir(exist_ok=True)
            dest.chmod(0o755)
            # Each attempt gets a new temporary name, so an old leftover would only be counted, never resumed.
            remove_incomplete(dest, self.root)
            args = [str(Path(sys.executable).with_name("hf")), "download", job["repo"],
                    "--revision", job["revision"], "--local-dir", str(dest), "--max-workers", "4"]
            if job["backend"] == "llama-server":
                args += ["--", *(file["path"] for file in files)]
            else:
                args.extend(("--exclude", "*.gguf"))
            with log_path.open("wb") as log:
                self.process = await asyncio.create_subprocess_exec(
                    *args, stdout=log, stderr=asyncio.subprocess.STDOUT, umask=0o022
                )
                job["status"] = "running"
                started = time.monotonic()
                initial = job["downloaded"]
                while self.process.returncode is None:
                    final_size = sum(file_size(dest / f["path"]) for f in files)
                    partial_size = sum(file_size(f) for f in (dest / ".cache").rglob("*.incomplete"))
                    job["downloaded"] = min(job["bytes"], final_size + partial_size)
                    job["speed"] = max(0, job["downloaded"] - initial) / max(1, time.monotonic() - started)
                    self.update(job)
                    try:
                        await asyncio.wait_for(self.process.wait(), timeout=3)
                    except TimeoutError:
                        continue
                if self.process.returncode or not all(
                    (dest / f["path"]).is_file() and (
                        not f["bytes"] or (dest / f["path"]).stat().st_size == f["bytes"]
                    ) for f in files
                ):
                    raise RuntimeError("Hugging Face indirmesi tamamlanamadı.")
                job.update(status="completed", downloaded=job["bytes"], speed=0)
        except asyncio.CancelledError:
            job.update(status="cancelled", speed=0)
            if self.process and self.process.returncode is None:
                self.process.terminate()
                try:
                    await asyncio.wait_for(self.process.wait(), 5)
                except TimeoutError:
                    self.process.kill()
                    await self.process.wait()
            remove_incomplete(dest, self.root)
            raise
        except (OSError, RuntimeError) as exc:
            job.update(status="failed", error=str(exc), speed=0)
        finally:
            job["finished"] = int(time.time())
            self.update(job)
            self.process = None
            self.active_id = None

    async def cancel(self, job_id):
        if self.active_id != job_id or not self.task or self.task.done():
            return False
        self.task.cancel()
        try:
            await self.task
        except asyncio.CancelledError:
            pass
        return True
