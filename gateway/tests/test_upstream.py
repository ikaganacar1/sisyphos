import httpx
import pytest

from sisyphos_gateway.upstream import Upstream, UpstreamError, state_value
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
    assert (error.value.code, error.value.message) == ("model_error", "Model bir hata döndürdü.")


@pytest.mark.anyio
async def test_model_error_keeps_message(upstream, fake):
    fake.fail_with = (500, "CUDA out of memory")
    with pytest.raises(UpstreamError) as error:
        await collect(upstream, {})
    assert (error.value.code, error.value.message) == ("model_error", "Model bir hata döndürdü.")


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


class BrokenStream(httpx.AsyncByteStream):
    async def __aiter__(self):
        yield b'data: {"choices":[{"delta":{"content":"Mer"}}]}\n\n'
        raise httpx.ReadError("connection lost")


@pytest.mark.anyio
async def test_disconnect_after_the_stream_opened_is_interrupted():
    def handler(request):
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, stream=BrokenStream())

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    pieces = []
    with pytest.raises(UpstreamError) as error:
        async for piece in client.chat_stream(CHAT, {}):
            pieces.append(piece)
    await client.aclose()
    assert pieces == ["Mer"] and error.value.code == "stream_interrupted"


@pytest.mark.anyio
async def test_connect_failure_before_the_stream_is_unreachable():
    def handler(request):
        raise httpx.ConnectError("refused")

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    with pytest.raises(UpstreamError) as error:
        await collect(client, {})
    await client.aclose()
    assert error.value.code == "upstream_unreachable"


@pytest.mark.anyio
async def test_non_dict_json_lines_are_ignored():
    body = (b"data: [1,2]\n\n"
            b'data: {"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}\n\n'
            b"data: [DONE]\n\n")

    def handler(request):
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=body)

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    assert await collect(client, {}) == ["Hi"]
    await client.aclose()


@pytest.mark.parametrize("raw,expected", [
    ("running", "ready"), ("ready", "ready"), ("starting", "loading"), ("loading", "loading"),
    ("stopping", "unloading"), ("stopped", "unloaded"), ("shutdown", "unloaded"),
    ("unloaded", "unloaded"), ("weird", "unknown"), ("failed", "unknown"), ("unknown", "unknown")])
def test_state_vocabulary_is_normalised(raw, expected):
    assert state_value(raw) == expected
    assert state_value({"value": raw}) == expected


@pytest.mark.anyio
async def test_status_normalises_llama_swap_words(upstream, fake):
    fake.states.update({"muse-fast": "starting", "qwen3.8-27b": "stopping", "embedding-gemma2": "shutdown"})
    assert await upstream.status() == {"muse-fast": "loading", "qwen3.8-27b": "unloading",
                                       "embedding-gemma2": "unloaded"}


LEAK = "Traceback /opt/x.py http://127.0.0.1:11345"


@pytest.mark.anyio
async def test_raw_upstream_text_never_reaches_the_message(upstream, fake):
    fake.fail_with = (500, LEAK)
    with pytest.raises(UpstreamError) as error:
        await collect(upstream, {})
    assert error.value.message == "Model bir hata döndürdü."
    assert "Traceback" not in str(error.value) and "11345" not in error.value.message


@pytest.mark.anyio
async def test_get_error_body_is_replaced(fake):
    def handler(request):
        return httpx.Response(500, json={"detail": LEAK})

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    with pytest.raises(UpstreamError) as error:
        await client.status()
    await client.aclose()
    assert error.value.code == "upstream_error"
    assert error.value.message == "Model sunucusundan beklenmeyen bir yanıt geldi."


@pytest.mark.anyio
async def test_model_action_error_is_replaced():
    def handler(request):
        return httpx.Response(500, json={"detail": LEAK})

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    with pytest.raises(UpstreamError) as error:
        await client.model_action("load", "x")
    await client.aclose()
    assert (error.value.code, error.value.message) == ("model_action_failed", "Model işlemi tamamlanamadı.")


@pytest.mark.anyio
async def test_in_stream_error_is_replaced():
    body = ('data: {"error": {"message": "' + LEAK + '"}}\n\n').encode()

    def handler(request):
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=body)

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    with pytest.raises(UpstreamError) as error:
        await collect(client, {})
    await client.aclose()
    assert error.value.message == "Model bir hata döndürdü."


@pytest.mark.anyio
async def test_fixed_messages_for_unreachable_timeout_busy():
    def refuse(request):
        raise httpx.ConnectError("refused " + LEAK)

    def slow(request):
        raise httpx.ReadTimeout("slow " + LEAK)

    for handler, code, message in ((refuse, "upstream_unreachable", "Model sunucusuna ulaşılamıyor."),
                                   (slow, "upstream_timeout", "Model sunucusu zamanında yanıt vermedi.")):
        client = Upstream("http://panel", transport=httpx.MockTransport(handler))
        with pytest.raises(UpstreamError) as error:
            await collect(client, {})
        await client.aclose()
        assert (error.value.code, error.value.message) == (code, message)


@pytest.mark.anyio
async def test_busy_message(upstream, fake):
    fake.busy_times = 1
    with pytest.raises(UpstreamError) as error:
        await collect(upstream, {})
    assert error.value.message == "Model sunucusu şu an dolu."


def test_raw_text_is_logged_truncated(caplog):
    from sisyphos_gateway.upstream import classify
    with caplog.at_level("WARNING"):
        classify(500, httpx.Headers(), "x" * 900)
    assert any("x" * 500 in r.getMessage() and "x" * 501 not in r.getMessage() for r in caplog.records)


@pytest.mark.anyio
async def test_garbage_data_line_is_a_stream_interruption():
    body = (b'data: {"choices":[{"delta":{"content":"Hi"}}]}\n\n'
            b"data: {oops\n\n"
            b"data: [DONE]\n\n")

    def handler(request):
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=body)

    client = Upstream("http://panel", transport=httpx.MockTransport(handler))
    pieces = []
    with pytest.raises(UpstreamError) as error:
        async for piece in client.chat_stream(CHAT, {}):
            pieces.append(piece)
    await client.aclose()
    assert pieces == ["Hi"] and error.value.code == "stream_interrupted"
    assert error.value.message == "Model akışı yarıda kesildi."


@pytest.mark.anyio
async def test_on_open_is_called_once_before_any_chunk_and_not_on_http_errors():
    seen = []
    body = b'data: {"choices":[{"delta":{"content":"Hi"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n'
    client = Upstream("http://panel", transport=httpx.MockTransport(
        lambda request: httpx.Response(200, headers={"content-type": "text/event-stream"}, content=body)))
    async for piece in client.chat_stream(CHAT, {}, on_open=lambda: seen.append("open")):
        seen.append(piece)
    await client.aclose()
    assert seen == ["open", "Hi"]

    failing = Upstream("http://panel", transport=httpx.MockTransport(lambda request: httpx.Response(500, text="x")))
    with pytest.raises(UpstreamError):
        async for _ in failing.chat_stream(CHAT, {}, on_open=lambda: seen.append("never")):
            pass
    await failing.aclose()
    assert "never" not in seen


@pytest.mark.anyio
async def test_a_redirect_is_an_upstream_error_and_never_opens():
    seen = []
    client = Upstream("http://panel", transport=httpx.MockTransport(
        lambda request: httpx.Response(302, headers={"location": "http://elsewhere/"})))
    with pytest.raises(UpstreamError) as error:
        async for _ in client.chat_stream(CHAT, {}, on_open=lambda: seen.append("open")):
            pass
    await client.aclose()
    assert error.value.code == "upstream_error" and seen == []
    assert error.value.message == "Model sunucusundan beklenmeyen bir yanıt geldi."
