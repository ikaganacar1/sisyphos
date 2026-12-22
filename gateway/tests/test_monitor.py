from types import SimpleNamespace

import httpx
import pytest

from sisyphos_gateway.config import Settings
from sisyphos_gateway.events import EventBus
from sisyphos_gateway.monitor import LOAD_SAMPLES, Monitor
from sisyphos_gateway.store import ALL_DEVICES, Store
from sisyphos_gateway.upstream import Upstream
from tests.fake_upstream import FakeUpstream

GIB = 1024 ** 3


@pytest.fixture
async def rig(tmp_path):
    fake = FakeUpstream()
    store = Store(tmp_path / "db.sqlite")
    clock = SimpleNamespace(now=0.0, free=500 * GIB)
    upstream = Upstream("http://panel", transport=httpx.ASGITransport(app=fake.app))
    monitor = Monitor(upstream=upstream, store=store, bus=EventBus(store),
                      settings=Settings(state_dir=tmp_path, model_disk=tmp_path), runs_active=lambda: 2,
                      clock=lambda: clock.now, disk_usage=lambda path: SimpleNamespace(free=clock.free))
    yield SimpleNamespace(fake=fake, store=store, clock=clock, monitor=monitor)
    await upstream.aclose()


def rules(store):
    return sorted((a["rule"], a["subject"]) for a in store.open_alerts())


@pytest.mark.anyio
async def test_gpu_hot_needs_sixty_seconds_and_resolves(rig):
    rig.fake.gpus[0]["temperature"] = "90"
    await rig.monitor.tick()
    assert rules(rig.store) == []
    rig.clock.now = 61
    await rig.monitor.tick()
    await rig.monitor.tick()
    assert rules(rig.store) == [("gpu_hot", "gpu0")]
    rig.fake.gpus[0]["temperature"] = "60"
    await rig.monitor.tick()
    assert rules(rig.store) == []
    assert [e["type"] for e in rig.store.events_after(0, device_id=ALL_DEVICES)] == ["monitor.alert", "monitor.resolved"]
    snapshot = rig.monitor.snapshot
    assert snapshot["gpus"][0]["temp_c"] == 60.0 and snapshot["gpus"][0]["mem_total_mib"] == 24576.0
    assert snapshot["gateway_inflight"] == 2 and snapshot["router_online"] is True
    assert snapshot["running"] == [{"model": "muse-fast", "state": "ready"}]


@pytest.mark.anyio
async def test_router_down_then_back(rig):
    rig.fake.online = False
    await rig.monitor.tick()
    rig.clock.now = 61
    await rig.monitor.tick()
    assert rules(rig.store) == [("router_down", "router")]
    assert rig.monitor.snapshot["router_online"] is False
    rig.fake.online = True
    await rig.monitor.tick()
    assert rules(rig.store) == []


@pytest.mark.anyio
async def test_model_load_failed_is_immediate(rig):
    rig.fake.loading_items = [{"model": "qwen3.8-27b", "state": "failed", "stage": "Başlatma başarısız", "elapsed_s": 3}]
    await rig.monitor.tick()
    assert rules(rig.store) == [("model_load_failed", "qwen3.8-27b")]
    rig.fake.loading_items = []
    await rig.monitor.tick()
    assert rules(rig.store) == []


@pytest.mark.anyio
async def test_disk_low_is_immediate(rig):
    rig.clock.free = 5 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == [("disk_low", "models")]
    assert rig.monitor.snapshot["alerts"][0]["rule"] == "disk_low"


import asyncio
import json
import logging

from sisyphos_gateway.monitor import Monitor as _Monitor


def make_monitor(rig, **kw):
    return _Monitor(upstream=rig.monitor._upstream, store=rig.store, bus=EventBus(rig.store),
                    settings=rig.monitor._settings, runs_active=lambda: 0, clock=lambda: rig.clock.now,
                    disk_usage=kw.get("disk_usage", lambda path: SimpleNamespace(free=rig.clock.free)))


@pytest.mark.anyio
async def test_disk_error_still_updates_snapshot_and_opens_disk_low(rig):
    def boom(path):
        raise OSError("gone")

    rig.monitor._disk_usage = boom
    await rig.monitor.tick()
    assert rig.monitor.snapshot["sampled_at"] is not None
    assert rules(rig.store) == [("disk_low", "models")]
    assert "okunamıyor" in rig.store.open_alerts()[0]["body"]
    assert rig.monitor.snapshot["disk_free_bytes"] is None


@pytest.mark.anyio
async def test_status_failure_keeps_gpus_and_holds_router_down(rig):
    rig.fake.fail_paths = {"/api/status"}
    rig.fake.gpus[0]["temperature"] = "90"
    await rig.monitor.tick()
    assert len(rig.monitor.snapshot["gpus"]) == 1
    assert rules(rig.store) == []
    rig.clock.now = 61
    await rig.monitor.tick()
    assert rules(rig.store) == [("gpu_hot", "gpu0"), ("router_down", "router")]
    body = [a for a in rig.store.open_alerts() if a["rule"] == "router_down"][0]["body"]
    assert "llama-swap" in body


@pytest.mark.anyio
async def test_overview_failure_body_names_panel(rig):
    rig.fake.fail_paths = {"/api/overview"}
    await rig.monitor.tick()
    rig.clock.now = 61
    await rig.monitor.tick()
    body = rig.store.open_alerts()[0]["body"]
    assert "Panel" in body


@pytest.mark.anyio
async def test_stale_gpu_hot_since_cleared_and_alert_resolved_when_row_missing(rig):
    rig.fake.gpus[0]["temperature"] = "90"
    await rig.monitor.tick()
    rig.clock.now = 61
    await rig.monitor.tick()
    assert rules(rig.store) == [("gpu_hot", "gpu0")]
    rig.fake.gpus = []
    await rig.monitor.tick()
    assert rules(rig.store) == []


@pytest.mark.anyio
async def test_panel_down_keeps_gpu_hot_but_needs_fresh_hold(rig):
    rig.fake.gpus[0]["temperature"] = "90"
    await rig.monitor.tick()
    rig.clock.now = 61
    await rig.monitor.tick()
    rig.fake.online = False
    rig.clock.now = 70
    await rig.monitor.tick()
    assert ("gpu_hot", "gpu0") in rules(rig.store)
    assert not any(k[0] == "gpu_hot" for k in rig.monitor._since)
    rig.store.resolve_alert("gpu_hot", "gpu0")
    rig.fake.online = True
    rig.clock.now = 100
    await rig.monitor.tick()
    assert ("gpu_hot", "gpu0") not in rules(rig.store)
    rig.clock.now = 161
    await rig.monitor.tick()
    assert ("gpu_hot", "gpu0") in rules(rig.store)


@pytest.mark.anyio
async def test_loading_error_keeps_model_load_failed_open(rig):
    rig.store.open_alert("model_load_failed", "qwen3.8-27b", "warning", "t", "b")
    rig.fake.fail_paths = {"/api/loading"}
    await rig.monitor.tick()
    assert rules(rig.store) == [("model_load_failed", "qwen3.8-27b")]


@pytest.mark.anyio
async def test_bad_rows_do_not_break_tick(rig, caplog):
    rig.fake.gpus = [{"index": "[N/A]", "temperature": "nan", "name": "x"},
                     {"index": "1", "temperature": "nan", "used": "inf", "total": "24576"}]
    rig.fake.loading_items = [{"state": "failed"}]
    with caplog.at_level(logging.WARNING):
        await rig.monitor.tick()
    snap = rig.monitor.snapshot
    assert [g["index"] for g in snap["gpus"]] == [1]
    assert snap["gpus"][0]["temp_c"] is None and snap["gpus"][0]["mem_used_mib"] is None
    json.dumps(snap, allow_nan=False)
    assert "index" in caplog.text


@pytest.mark.anyio
async def test_disk_low_hysteresis(rig):
    rig.clock.free = 19 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == [("disk_low", "models")]
    rig.clock.free = 21 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == [("disk_low", "models")]
    rig.clock.free = 22 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == []
    rig.clock.free = 21 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == []
    rig.clock.free = 20 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == []


@pytest.mark.anyio
async def test_run_survives_failing_tick(rig):
    rig.monitor._settings = Settings(state_dir=rig.monitor._settings.state_dir, model_disk=rig.monitor._settings.model_disk,
                                     monitor_interval=0.01)
    calls = []
    real = rig.monitor.tick

    async def flaky():
        calls.append(1)
        if len(calls) == 1:
            raise RuntimeError("boom")
        await real()

    rig.monitor.tick = flaky
    task = asyncio.create_task(rig.monitor.run())
    for _ in range(200):
        if rig.monitor.snapshot["sampled_at"]:
            break
        await asyncio.sleep(0.01)
    task.cancel()
    assert len(calls) >= 2 and rig.monitor.snapshot["sampled_at"]


@pytest.mark.anyio
async def test_new_monitor_resolves_open_alert_on_first_tick(rig):
    rig.store.open_alert("disk_low", "models", "warning", "t", "b")
    rig.store.open_alert("gpu_hot", "gpu0", "warning", "t", "b")
    fresh = make_monitor(rig)
    await fresh.tick()
    assert rules(rig.store) == []


@pytest.mark.anyio
async def test_router_down_holds_sixty_seconds(rig):
    rig.fake.online = False
    await rig.monitor.tick()
    rig.clock.now = 59
    await rig.monitor.tick()
    assert rules(rig.store) == []
    rig.clock.now = 60
    await rig.monitor.tick()
    assert rules(rig.store) == [("router_down", "router")]


@pytest.mark.anyio
async def test_short_outage_never_alerts_and_hold_restarts(rig):
    rig.fake.online = False
    await rig.monitor.tick()
    rig.clock.now = 30
    rig.fake.online = True
    await rig.monitor.tick()
    rig.fake.online = False
    rig.clock.now = 80
    await rig.monitor.tick()
    rig.clock.now = 110
    await rig.monitor.tick()
    assert rules(rig.store) == []
    rig.clock.now = 140
    await rig.monitor.tick()
    assert rules(rig.store) == [("router_down", "router")]


@pytest.mark.anyio
async def test_disk_low_resolves(rig):
    rig.clock.free = 5 * GIB
    await rig.monitor.tick()
    rig.clock.free = 500 * GIB
    await rig.monitor.tick()
    assert rules(rig.store) == []


@pytest.mark.anyio
async def test_the_last_loads_of_each_card_are_kept_newest_last_and_bounded(rig):
    assert rig.monitor.snapshot["load"] == {"every_s": 10.0, "gpus": []}
    for value in range(LOAD_SAMPLES + 3):
        rig.fake.gpus = [{**rig.fake.gpus[0], "index": "0", "utilization": str(value)},
                         {**rig.fake.gpus[0], "index": "1", "utilization": "[N/A]"}]
        await rig.monitor.tick()
    load = rig.monitor.snapshot["load"]
    assert [gpu["index"] for gpu in load["gpus"]] == [0]  # a card that reports no load has no history, not zeros
    assert load["gpus"][0]["util_pct"] == list(range(3, LOAD_SAMPLES + 3))
