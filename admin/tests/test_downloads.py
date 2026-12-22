import asyncio
import os

import pytest

import downloads
from downloads import Downloads
from telemetry import Telemetry

REVISION = "a" * 40
CATALOG = {"repo": "owner/model", "revision": REVISION,
           "files": [{"path": "m.gguf", "bytes": 1000}]}


@pytest.fixture
def store(tmp_path):
    root = tmp_path / "huggingface"
    root.mkdir()
    state = tmp_path / "state"
    state.mkdir()
    return Downloads(Telemetry(state), root, state), root, state, tmp_path


def target(root):
    return root / "owner--model" / REVISION


def leftover(directory, name="abc123.incomplete", size=256):
    path = directory / ".cache" / "huggingface" / "download" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b"x" * size)
    return path


def fake_process(monkeypatch, command="sleep 30"):
    async def spawn(*args, **kwargs):
        kwargs.pop("umask", None)
        return await asyncio.create_subprocess_shell(command, stdout=kwargs["stdout"], stderr=kwargs["stderr"])
    monkeypatch.setattr(downloads.asyncio, "create_subprocess_exec", spawn)


def test_clean_removes_only_incomplete_files_of_the_target(store):
    manager, root, _, tmp = store
    dest = target(root)
    dest.mkdir(parents=True)
    mine = leftover(dest)
    final = dest / "m.gguf"
    final.write_bytes(b"y" * 10)
    outside = tmp / "outside"
    outside.mkdir()
    foreign = leftover(outside)
    neighbour = leftover(root / "other--repo" / REVISION)
    (dest / "link").symlink_to(outside)
    (dest / "file.incomplete").symlink_to(foreign)
    downloads.remove_incomplete(dest, root)
    assert not mine.exists()
    assert final.exists()
    assert foreign.exists(), "a link must not be followed"
    assert neighbour.exists()
    assert not os.path.lexists(dest / "file.incomplete")


def test_clean_refuses_a_target_outside_the_root_or_a_link(store):
    _, root, _, tmp = store
    outside = tmp / "elsewhere"
    foreign = leftover(outside)
    downloads.remove_incomplete(outside, root)
    assert foreign.exists()
    link = root / "linked"
    link.symlink_to(outside)
    downloads.remove_incomplete(link, root)
    assert foreign.exists()


def test_cancel_removes_the_partial_file(store, monkeypatch):
    async def scenario():
        manager, root, _, _ = store
        fake_process(monkeypatch)
        job = await manager.start(CATALOG, "llama-server", "m.gguf")
        await asyncio.sleep(0.3)
        partial = leftover(target(root))
        await manager.cancel(job["id"])
        return partial, manager.list()[0]
    partial, saved = asyncio.run(scenario())
    assert not partial.exists()
    assert saved["status"] == "cancelled"


def test_leftover_is_gone_before_a_job_counts_progress(store, monkeypatch):
    async def scenario():
        manager, root, _, _ = store
        stale = leftover(target(root), size=256)
        fake_process(monkeypatch)
        job = await manager.start(CATALOG, "llama-server", "m.gguf")
        await asyncio.sleep(0.5)
        progress = manager.list()[0]["downloaded"]
        await manager.cancel(job["id"])
        return stale, progress
    stale, progress = asyncio.run(scenario())
    assert not stale.exists()
    assert progress == 0


def test_restart_cleans_the_interrupted_job(store):
    manager, root, state, _ = store
    stale = leftover(target(root))
    manager.update({"id": "1", "repo": "owner/model", "revision": REVISION, "status": "running",
                    "backend": "llama-server", "file": "m.gguf", "path": str(target(root) / "m.gguf")})
    other = leftover(root / "owner--other" / REVISION)
    Downloads(manager.storage, root, state)
    assert not stale.exists()
    assert other.exists()
    assert manager.list()[0]["status"] == "interrupted"
