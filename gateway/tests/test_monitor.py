from types import SimpleNamespace

import httpx
import pytest

from sisyphos_gateway.config import Settings
from sisyphos_gateway.events import EventBus
from sisyphos_gateway.monitor import Monitor
from sisyphos_gateway.store import Store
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
    assert [e["type"] for e in rig.store.events_after(0)] == ["monitor.alert", "monitor.resolved"]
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
