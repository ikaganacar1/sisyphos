import asyncio
import time

import httpx
import pytest

from sisyphos_gateway.errors import ApiError
from sisyphos_gateway.events import EventBus
from sisyphos_gateway.models import Capabilities, ModelCatalog, load_capabilities
from sisyphos_gateway.store import Store
from sisyphos_gateway.upstream import Upstream
from tests.fake_upstream import FakeUpstream

CAPS = Capabilities(default_text="muse-fast", default_vision="qwen3.8-27b", vision={"qwen3.8-27b": False})


def job(state: str, stage: str, started_at: float) -> dict:
    return {"model": "qwen3.8-27b", "state": state, "stage": stage, "elapsed_s": 5, "started_at": started_at}


@pytest.fixture
def fake():
    return FakeUpstream()


@pytest.fixture
async def catalog(fake, monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.models.LOADING_POLL_SECONDS", 0.01)
    upstream = Upstream("http://panel", transport=httpx.ASGITransport(app=fake.app))
    yield ModelCatalog(upstream, CAPS)
    await upstream.aclose()


def test_load_capabilities(tmp_path):
    path = tmp_path / "caps.yaml"
    path.write_text("default_text: a\ndefault_vision: b\nmodels:\n  b:\n    vision: true\n    verified: true\n  c:\n    vision: false\n")
    assert load_capabilities(path) == Capabilities(default_text="a", default_vision="b", vision={"b": True})


@pytest.mark.anyio
async def test_list_hides_embeddings_and_marks_vision(catalog, fake):
    fake.models[0]["tuned"] = True
    fake.loading_items = [job("starting", "Ağırlıklar okunuyor", time.time())]
    items = {item["name"]: item for item in await catalog.list()}
    assert set(items) == {"muse-fast", "qwen3.8-27b"}
    assert items["muse-fast"]["tuning_active"] is True and items["muse-fast"]["state"] == "ready"
    assert items["qwen3.8-27b"]["capabilities"] == {"text": True, "vision": True, "tools": False}
    assert items["qwen3.8-27b"]["verified"] is False
    assert items["qwen3.8-27b"]["loading"] == {"stage": "Ağırlıklar okunuyor", "elapsed_s": 5}


@pytest.mark.anyio
async def test_exists_ignores_embedding_models(catalog):
    assert await catalog.exists("muse-fast") is True
    assert await catalog.exists("embedding-gemma2") is False


def test_choose_switches_to_vision_model_for_images():
    catalog = ModelCatalog(None, CAPS)
    assert catalog.choose(None, False) == ("muse-fast", False)
    assert catalog.choose("muse-fast", True) == ("qwen3.8-27b", True)
    assert catalog.choose("qwen3.8-27b", True) == ("qwen3.8-27b", False)


def test_choose_for_a_photo_of_an_earlier_turn():
    caps = Capabilities(default_text="t", default_vision="v", vision={"v": True})
    assert ModelCatalog(None, caps).choose("t", False, history_image=True) == ("v", True)
    blind = Capabilities(default_text="t", default_vision=None, vision={})
    assert ModelCatalog(None, blind).choose("t", False, history_image=True) == ("t", False)  # never blocks a new text


def test_choose_without_vision_model_fails():
    catalog = ModelCatalog(None, Capabilities(default_text="muse-fast", default_vision=None, vision={}))
    with pytest.raises(ApiError) as error:
        catalog.choose(None, True)
    assert error.value.code == "no_vision_model"


@pytest.mark.anyio
async def test_watch_loading_relays_stage_changes(catalog, fake, tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    since = time.time()
    fake.loading_items = [job("starting", "KV belleği", since)]
    watcher = asyncio.create_task(catalog.watch_loading(bus, "qwen3.8-27b", since))
    await asyncio.sleep(0.05)
    fake.loading_items = [job("ready", "Model hazır", since)]
    assert await asyncio.wait_for(watcher, 1) == "ready"
    assert [e["data"]["stage"] for e in bus.replay(0)] == ["KV belleği", "Model hazır"]


@pytest.mark.anyio
async def test_watch_loading_ignores_the_previous_load(catalog, fake, tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    fake.loading_items = [job("failed", "Başlatma başarısız", time.time() - 100)]
    watcher = asyncio.create_task(catalog.watch_loading(bus, "qwen3.8-27b", time.time()))
    await asyncio.sleep(0.05)
    assert bus.replay(0) == [] and not watcher.done()
    watcher.cancel()


@pytest.mark.anyio
async def test_load_failed_since(catalog, fake):
    now = time.time()
    fake.loading_items = [job("failed", "Başlatma başarısız", now)]
    assert await catalog.load_failed_since("qwen3.8-27b", now) is True
    fake.loading_items = [job("failed", "Başlatma başarısız", now - 100)]
    assert await catalog.load_failed_since("qwen3.8-27b", now) is False
    fake.loading_items = [job("stopped", "Yükleme durduruldu", now)]
    assert await catalog.load_failed_since("qwen3.8-27b", now) is False


@pytest.mark.anyio
async def test_watch_loading_publishes_contract_states(catalog, fake, tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    since = time.time()
    fake.loading_items = [job("starting", "KV belleği", since)]
    watcher = asyncio.create_task(catalog.watch_loading(bus, "qwen3.8-27b", since))
    await asyncio.sleep(0.05)
    fake.loading_items = [job("stopped", "Yükleme durduruldu", since)]
    assert await asyncio.wait_for(watcher, 1) == "stopped"  # the raw state still drives decisions
    assert [e["data"]["state"] for e in bus.replay(0)] == ["loading", "unloaded"]


def test_loading_state_vocabulary():
    from sisyphos_gateway.models import loading_state
    assert [loading_state(s) for s in ("starting", "ready", "failed", "stopped", "weird", None)] == \
        ["loading", "ready", "failed", "unloaded", "unknown", "unknown"]


def state_events(bus):
    return [e["data"]["state"] for e in bus.replay(0) if e["type"] == "model.state"]


@pytest.mark.anyio
async def test_settle_follows_loading_to_ready_and_publishes_it_once(catalog, fake, tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    fake.states["qwen3.8-27b"] = "loading"
    task = asyncio.create_task(catalog.settle(bus, "qwen3.8-27b", timeout_s=2, interval_s=0.01))
    await asyncio.sleep(0.05)
    assert not task.done() and state_events(bus) == []
    fake.states["qwen3.8-27b"] = "ready"
    await asyncio.wait_for(task, 1)
    assert state_events(bus) == ["ready"]


@pytest.mark.anyio
async def test_settle_publishes_unknown_when_loading_never_ends(catalog, fake, tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    fake.states["qwen3.8-27b"] = "loading"
    await asyncio.wait_for(catalog.settle(bus, "qwen3.8-27b", timeout_s=0.05, interval_s=0.01), 1)
    assert state_events(bus) == ["unknown"]


@pytest.mark.anyio
async def test_settle_publishes_a_settled_state_at_once(catalog, fake, tmp_path):
    bus = EventBus(Store(tmp_path / "db.sqlite"))
    await catalog.settle(bus, "qwen3.8-27b", timeout_s=1, interval_s=0.01)
    assert state_events(bus) == ["unloaded"]


@pytest.mark.anyio
@pytest.mark.parametrize("fields,context", [
    ({"max-model-len": "65536"}, 65536), ({"context": "32768"}, 32768), ({"context": "32768", "parallel": "4"}, 8192),
    ({"max-model-len": "auto"}, None), ({"context": "0"}, None), ({}, None), (None, None)])
async def test_the_context_of_a_model_is_what_one_request_may_use(catalog, fake, fields, context):
    fake.models[0]["fields"] = fields
    assert await catalog.context("muse-fast") == context


@pytest.mark.anyio
async def test_a_context_that_cannot_be_read_is_not_known(catalog, fake):
    assert await catalog.context("gone") is None
    fake.online = False
    fake.fail_paths.add("/api/config")
    assert await catalog.context("muse-fast") is None
