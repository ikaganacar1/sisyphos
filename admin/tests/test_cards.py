"""What the panel reads from the graphics cards, above all how long heat made a card hold itself back."""

import asyncio
import subprocess

import pytest

import telemetry

CARD = ["0", "GPU-a", "RTX", "338", "24576", "0", "42", "17.96", "30", "350.00"]


class NoRouter:
    async def get(self, *args, **kwargs):
        raise telemetry.httpx.ConnectError("down")


@pytest.fixture
def watcher(tmp_path):
    return telemetry.Telemetry(tmp_path)


def smi(monkeypatch, heat):
    def query(text):
        if "slowdown" not in text:
            return iter([list(CARD)])
        if isinstance(heat, Exception):
            raise heat
        return iter([["GPU-a", *heat]])
    monkeypatch.setattr(telemetry, "query_smi", query)


def test_the_query_and_the_names_of_its_answers_belong_together():
    assert len(telemetry.GPU_QUERY.split(",")) == len(telemetry.GPU_FIELDS) == len(CARD)


def test_only_the_slowdown_of_the_last_hour_counts(watcher):
    slowed = lambda total, now: watcher.slowed_last_hour("GPU-a", total, now)
    assert slowed(100.0, 0) == 0.0  # what happened before the panel looked is not news
    assert slowed(118.5, 600) == 18.5
    assert slowed(118.5, 3600) == 18.5
    assert slowed(118.5, 4300) == 0.0
    assert slowed(2.0, 4310) == 0.0 and slowed(9.0, 4320) == 7.0  # the driver was restarted and counts from zero


@pytest.mark.parametrize("heat, expected", [
    (["18047276", "1288702"], 0.0), (["18047276", "[N/A]"], 0.0), (["[N/A]", "[N/A]"], None),
    (subprocess.CalledProcessError(2, "nvidia-smi"), None),  # a driver that does not know the counters
])
def test_a_card_stays_visible_when_its_heat_counters_cannot_be_read(watcher, monkeypatch, heat, expected):
    smi(monkeypatch, heat)
    asyncio.run(watcher.sample(NoRouter()))
    card = watcher.current["gpus"][0]
    assert (card["temperature"], card["fan"], card["power_limit"]) == ("42", "30", "350.00")
    assert card["slowed_s"] == expected and card["history"][-1]["temperature"] == 42.0


def test_the_overview_carries_minutes_and_the_whole_hour_is_there_when_asked(panel, watcher, monkeypatch):
    points = watcher.board_history["GPU-a"]
    points.extend({"at": at, "memory": 1.0, "load": 2.0, "temperature": 3.0} for at in range(0, 7200, 10))
    assert len(points) == 360  # an hour, not everything since the panel started
    smi(monkeypatch, ["0", "0"])
    asyncio.run(watcher.sample(NoRouter()))
    assert len(watcher.current["gpus"][0]["history"]) == telemetry.SHORT_HISTORY
    monkeypatch.setattr(panel.app.state, "telemetry", watcher)
    hour = panel.get("/api/gpu-hour").json()["GPU-a"]
    assert len(hour) == 360 and hour[-1]["temperature"] == 42.0


def test_the_two_counters_are_not_added_up(monkeypatch):
    smi(monkeypatch, ["18000000", "1200000"])  # both may run at the same moment
    assert telemetry.heat_slowdowns() == {"GPU-a": 18.0}
