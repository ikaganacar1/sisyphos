"""The stages of a model start, read from the engines' own logs. The phone shows them too."""

import asyncio
import json
import time
from pathlib import Path

import pytest

import loading
from loading import Loading, Startup

LOG = Path(__file__).parent / "data" / "agent-live.log"


def moment(text):
    return time.mktime(time.strptime(text, "%Y-%m-%d %H:%M:%S"))


@pytest.fixture
def clock(monkeypatch):
    """Sets the time that loading.py sees."""
    now = [0.0]
    monkeypatch.setattr(loading.time, "time", lambda: now[0])

    def set_to(text):
        now[0] = moment(text)
    return set_to


def test_the_stages_of_a_real_start():
    job = Startup("muse-agent", {"cmd": "vllm serve"})
    job.start = moment("2026-12-21 16:43:42")
    for line in LOG.read_text().splitlines():
        job.line(line)
    details = [event["detail"] for event in job.events]
    assert any("5 / 5" in detail for detail in details)
    assert not any("1,472" in detail for detail in details[:-5])  # lines of the start before this one do not count


def test_a_known_line_is_told_without_its_text():
    job = Startup("m", {"cmd": "llama-server"})
    job.line("Out of memory --token=hidden")
    assert "Bellek" in job.view()["stage"] and "hidden" not in json.dumps(job.view())


def test_a_job_ends_with_its_model_and_is_forgotten_after_a_while():
    async def scenario():
        tracker = Loading()
        tracker.update(None, [dict(model="X", state="starting", cmd="llama-server")])
        first = tracker.jobs["X"]
        first.line("offloaded 54/54 layers to GPU")
        assert "54 / 54" in first.events[-1]["detail"]
        tracker.update(None, [dict(model="X", state="ready")])
        assert first.state == "ready"
        tracker.update(None, [dict(model="X", state="starting", cmd="vllm")])
        tracker.update(None, [])
        assert tracker.jobs["X"].state == "failed"
        tracker.jobs["X"].end -= 31
        tracker.update(None, [])
        assert not tracker.jobs
    asyncio.run(scenario())


@pytest.mark.parametrize("start,middle,end", [
    ("2026-12-30 23:58:00", "2026-12-30 23:59:00", "2026-12-31 00:01:00"),
    ("2026-12-31 23:58:00", "2026-12-31 23:59:00", "2027-01-01 00:01:00"),  # vLLM's lines name no year
    ("2027-01-01 00:00:30", "2027-01-01 00:01:00", "2027-01-01 00:02:00")])
def test_a_start_that_goes_on_past_midnight(clock, start, middle, end):
    clock(start)
    job = Startup("m", {"cmd": "vllm serve"})
    job.line("INFO 12-29 10:00:00 [x.py:1] Resolved architecture: Old")      # an earlier start of the same model
    job.line("INFO 12-31 23:57:00 [x.py:1] Resolved architecture: JustNow")  # ... also one just before this one
    clock(middle)
    job.line(f"INFO {middle[5:]} [x.py:1] Starting to load model")
    clock(end)
    job.line(f"INFO {end[5:]} [x.py:1] Model loading took 20.5 GiB")
    assert [event["text"] for event in job.events] == ["Model başlatılıyor", "Ağırlıklar okunuyor", "Ağırlıklar bellekte"]
