"""deploy/sweep.py with real processes: what a crashed model leaves behind ends, everything else stays."""

import importlib.util
import os
import re
import signal
import subprocess
import sys
import uuid
from pathlib import Path

import pytest

from tests.test_deploy import ROOT

# Like vLLM: workers that do not end on SIGTERM, Python's resource tracker, and shared memory that the tracker removes.
MODEL = """
import multiprocessing, signal, sys, time
from multiprocessing import shared_memory
signal.signal(signal.SIGTERM, signal.SIG_IGN)
memory = shared_memory.SharedMemory(create=True, size=4096, name=sys.argv[1])
for _ in range(2):
    multiprocessing.get_context("spawn").Process(target=time.sleep, args=(60,)).start()
print("up", flush=True)
time.sleep(60)
"""


@pytest.fixture
def sweep(monkeypatch):
    spec = importlib.util.spec_from_file_location("sweep", ROOT / "deploy/sweep.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setattr(module, "GRACE", 0)
    return module


@pytest.fixture
def start():
    models = []

    def model():
        memory = f"sweep-{uuid.uuid4().hex}"
        leader = subprocess.Popen([sys.executable, "-c", MODEL, memory], stdout=subprocess.PIPE, start_new_session=True)
        models.append((leader, memory))
        assert leader.stdout.readline() == b"up\n"
        return leader, Path("/dev/shm") / memory

    yield model
    for leader, memory in models:
        try:
            os.killpg(leader.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        leader.wait()
        (Path("/dev/shm") / memory).unlink(missing_ok=True)


def group(leader) -> list[str]:
    return subprocess.run(["pgrep", "-g", str(leader.pid)], capture_output=True, text=True).stdout.split()


def crash(leader) -> None:
    leader.kill()
    leader.wait()


def test_what_a_crashed_model_leaves_behind_is_ended_and_a_running_model_stays(sweep, start, tmp_path, capsys):
    (crashed, memory), (running, other) = start(), start()
    crash(crashed)
    assert len(group(crashed)) == 3 and len(group(running)) == 4  # two workers and the tracker; and the leader
    listed = tmp_path / "cgroup.procs"
    listed.write_text("\n".join(group(crashed) + group(running)))
    sweep.main(listed)
    assert group(crashed) == [] and len(group(running)) == 4
    assert not memory.exists() and other.exists()  # the tracker had the time to remove it
    assert "3 processes" in capsys.readouterr().out


def test_workers_that_end_on_their_own_are_not_touched(sweep, start, tmp_path, monkeypatch, capsys):
    leader, _ = start()
    crash(leader)
    listed = tmp_path / "cgroup.procs"
    listed.write_text("\n".join(group(leader)))
    monkeypatch.setattr(sweep.time, "sleep", lambda seconds: listed.write_text(""))  # they end during the grace period
    sweep.main(listed)
    assert capsys.readouterr().out == "" and len(group(leader)) == 3


def test_a_group_is_only_ended_when_it_was_there_before_the_grace_period_too(sweep, start, tmp_path, monkeypatch):
    first, second = start()[0], start()[0]
    crash(first), crash(second)
    listed = tmp_path / "cgroup.procs"
    listed.write_text("\n".join(group(first)))
    pids = group(second)
    monkeypatch.setattr(sweep.time, "sleep", lambda seconds: listed.write_text("\n".join(pids)))
    sweep.main(listed)
    assert len(group(second)) == 3


def test_without_a_router_there_is_nothing_to_do(sweep, tmp_path):
    sweep.main(tmp_path / "missing")


def test_the_unit_runs_as_the_router_and_reads_the_routers_service():
    unit = (ROOT / "deploy/systemd/llama-swap-sweep.service").read_text()
    owner = re.compile(r"(?m)^User=(.+)$")
    assert owner.findall(unit) == owner.findall((ROOT / "llama-swap.service").read_text())
    installer = (ROOT / "deploy/install-router.sh").read_text()
    path = re.search(r"(?m)^SWEEP=(.+)$", installer)[1]
    assert f"\nExecStart=/usr/bin/python3 -I {path}\n" in unit
    assert "/llama-swap.service/cgroup.procs" in (ROOT / "deploy/sweep.py").read_text()
