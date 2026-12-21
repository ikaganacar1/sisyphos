import httpx
import pytest

from sisyphos_gateway.upstream import Upstream, UpstreamError
from tests.fake_upstream import FakeUpstream

CHAT = {"model": "muse-fast", "messages": []}


@pytest.fixture
def fake():
    return FakeUpstream()


@pytest.fixture
async def upstream(fake):
    client = Upstream("http://panel", transport=httpx.ASGITransport(app=fake.app))
    yield client
    await client.aclose()


async def collect(upstream, info):
    return [piece async for piece in upstream.chat_stream(CHAT, info)]


@pytest.mark.anyio
async def test_status_is_flattened_and_normalised(upstream, fake):
    fake.states["qwen3.8-27b"] = "running"
    states = await upstream.status()
    assert (states["muse-fast"], states["qwen3.8-27b"]) == ("ready", "ready")


@pytest.mark.anyio
async def test_chat_stream_yields_text_and_reports_the_finish(upstream, fake):
    info = {}
    assert "".join(await collect(upstream, info)) == "Merhaba!"
    assert info["usage"]["completion_tokens"] == 3 and info["finish_reason"] == "stop"
    assert info["reasoning"] is False
    assert fake.requests[-1]["stream"] is True


@pytest.mark.anyio
async def test_reasoning_is_not_part_of_the_answer(upstream, fake):
    fake.reasoning = ["Önce düşüneyim"]
    fake.reply = []
    info = {}
    assert await collect(upstream, info) == []
    assert info["reasoning"] is True


@pytest.mark.anyio
async def test_stream_without_a_finish_is_interrupted(upstream, fake):
    fake.cut_after = 1
    pieces = []
    with pytest.raises(UpstreamError) as error:
        async for piece in upstream.chat_stream(CHAT, {}):
            pieces.append(piece)
    assert pieces == ["Mer"] and error.value.code == "stream_interrupted"


@pytest.mark.anyio
async def test_capacity_503_is_busy(upstream, fake):
    fake.busy_times = 1
    with pytest.raises(UpstreamError) as error:
        await collect(upstream, {})
    assert error.value.code == "upstream_busy"


@pytest.mark.anyio
async def test_503_without_retry_after_is_a_model_error(upstream, fake):
    fake.fail_with = (503, "Model başlatılıyor")
    with pytest.raises(UpstreamError) as error:
        await collect(upstream, {})
    assert (error.value.code, error.value.message) == ("model_error", "Model başlatılıyor")


@pytest.mark.anyio
async def test_model_error_keeps_message(upstream, fake):
    fake.fail_with = (500, "CUDA out of memory")
    with pytest.raises(UpstreamError) as error:
        await collect(upstream, {})
    assert (error.value.code, error.value.message) == ("model_error", "CUDA out of memory")


@pytest.mark.anyio
async def test_model_action_sends_admin_header(upstream, fake):
    await upstream.model_action("load", "qwen3.8-27b")
    assert fake.actions == [("load", "qwen3.8-27b")]


@pytest.mark.anyio
async def test_unreachable_panel(fake):
    fake.online = False
    client = Upstream("http://panel", transport=httpx.ASGITransport(app=fake.app))
    with pytest.raises(UpstreamError) as error:
        await client.status()
    assert error.value.status == 503
    await client.aclose()
