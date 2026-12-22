"""The only client of the panel/gateway on 127.0.0.1:11435 (spec §3, §6)."""

import json
import logging
from collections.abc import AsyncIterator, Callable

import httpx

from .toolcalls import ToolCallAssembler

LOG = logging.getLogger(__name__)

# One vocabulary for REST: loading | ready | unloading | unloaded | unknown (`model.state` events add failed).
STATE_ALIASES = {"running": "ready", "starting": "loading", "stopping": "unloading",
                 "stopped": "unloaded", "shutdown": "unloaded"}
KNOWN_STATES = {"loading", "ready", "unloading", "unloaded"}  # anything else is reported as "unknown"
# The phone only ever sees these; raw panel/llama-swap text is logged, never forwarded.
MESSAGES = {
    "upstream_unreachable": "Model sunucusuna ulaşılamıyor.",
    "upstream_timeout": "Model sunucusu zamanında yanıt vermedi.",
    "upstream_busy": "Model sunucusu şu an dolu.",
    "model_error": "Model bir hata döndürdü.",
    "upstream_error": "Model sunucusundan beklenmeyen bir yanıt geldi.",
    "model_action_failed": "Model işlemi tamamlanamadı.",
    "stream_interrupted": "Model akışı yarıda kesildi.",
}


# The panel's load call blocks until the model is healthy; a big model takes well over 15 minutes.
MODEL_ACTION_TIMEOUT = httpx.Timeout(1800, connect=4)


class UpstreamError(Exception):
    def __init__(self, code: str, message: str, status: int | None = None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status


def state_value(value) -> str:
    state = str(value.get("value", "unknown")) if isinstance(value, dict) else str(value)
    state = STATE_ALIASES.get(state, state)
    return state if state in KNOWN_STATES else "unknown"


def fail(code: str, raw: str = "", status: int | None = None) -> UpstreamError:
    """UpstreamError with the fixed message of `code`; the raw upstream text only goes to the log."""
    if raw:
        LOG.warning("upstream %s (status %s): %s", code, status, raw[:500])
    return UpstreamError(code, MESSAGES[code], status)


def classify(status: int, headers, text: str) -> UpstreamError:
    """Only the panel's own pool-full answer (503 + Retry-After) is worth retrying."""
    if status == 503 and headers.get("retry-after"):
        return fail("upstream_busy", text, status)
    if status == 504:
        return fail("upstream_timeout", text, status)
    return fail("model_error", text, status)


class Upstream:
    ADMIN_HEADERS = {"X-Llama-Swap-Admin": "1"}

    def __init__(self, base_url: str, transport: httpx.AsyncBaseTransport | None = None):
        self._client = httpx.AsyncClient(base_url=base_url, transport=transport, trust_env=False,
                                         timeout=httpx.Timeout(900, connect=4))

    async def aclose(self) -> None:
        await self._client.aclose()

    async def _get_json(self, path: str, params: dict | None = None):
        try:
            response = await self._client.get(path, params=params, timeout=10)
        except httpx.HTTPError as exc:
            raise fail("upstream_unreachable", str(exc)) from exc
        if response.status_code >= 400:
            raise fail("upstream_error", response.text, response.status_code)
        try:
            return response.json()
        except ValueError as exc:
            raise fail("upstream_error", f"{path}: invalid JSON") from exc

    async def status(self) -> dict[str, str]:
        data = await self._get_json("/api/status")
        return {name: state_value(value) for name, value in data.items()}

    async def overview(self) -> dict:
        return await self._get_json("/api/overview")

    async def loading(self) -> dict:
        return await self._get_json("/api/loading")

    async def config_models(self) -> list[dict]:
        data = await self._get_json("/api/config")
        return [{"name": m["name"], "backend": m.get("backend", "raw"), "embeddings": bool(m.get("embeddings"))}
                for m in data["models"]]

    async def tuning(self, model: str) -> dict:
        return await self._get_json("/api/tuning", {"model": model})

    async def model_action(self, action: str, model: str) -> None:
        try:
            response = await self._client.post(f"/api/models/{action}", json={"model": model},
                                               headers=self.ADMIN_HEADERS, timeout=MODEL_ACTION_TIMEOUT)
        except httpx.HTTPError as exc:
            raise fail("upstream_unreachable", str(exc)) from exc
        if response.status_code >= 400:
            raise fail("model_action_failed", response.text, response.status_code)

    async def chat_stream(self, payload: dict, info: dict,
                          on_open: Callable[[], None] | None = None,
                          tool_calls: ToolCallAssembler | None = None) -> AsyncIterator[str]:
        """Yield the answer's content pieces of a streamed chat completion.

        Fills `info` with `usage` (may stay None), `finish_reason` and `reasoning` (whether thinking
        text was seen). Raises UpstreamError("stream_interrupted") if the stream ends without
        `[DONE]` or a finish_reason, or sends a `data:` line that is not JSON. `on_open` is called once,
        right after the status check passes and before any chunk is parsed. With `tool_calls`, the deltas of
        streamed tool calls go to that assembler; without it they are ignored as before.
        """
        body = {**payload, "stream": True, "stream_options": {"include_usage": True}}
        info.update(usage=None, finish_reason=None, reasoning=False)
        finished = False
        opened = False
        try:
            async with self._client.stream("POST", "/v1/chat/completions", json=body) as response:
                if response.status_code >= 400:
                    text = (await response.aread()).decode(errors="replace")
                    raise classify(response.status_code, response.headers, text)
                if response.status_code != 200:  # httpx does not follow redirects here
                    raise fail("upstream_error", f"unexpected status {response.status_code}", response.status_code)
                opened = True
                if on_open is not None:
                    on_open()
                async for line in response.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if not data:
                        continue
                    if data == "[DONE]":
                        finished = True
                        break
                    try:
                        chunk = json.loads(data)
                    except ValueError:
                        raise fail("stream_interrupted", f"invalid chunk: {data}") from None
                    if not isinstance(chunk, dict):
                        continue
                    if chunk.get("error"):
                        error = chunk["error"]
                        message = error.get("message", error) if isinstance(error, dict) else error
                        raise fail("model_error", str(message))
                    if chunk.get("usage"):
                        info["usage"] = chunk["usage"]
                    for choice in chunk.get("choices") or []:
                        delta = choice.get("delta") or {}
                        if delta.get("reasoning_content") or delta.get("reasoning"):
                            info["reasoning"] = True
                        if choice.get("finish_reason"):
                            info["finish_reason"] = choice["finish_reason"]
                            finished = True
                        if tool_calls is not None and delta.get("tool_calls"):
                            tool_calls.add(choice.get("index", 0), delta["tool_calls"])
                        if delta.get("content"):
                            yield delta["content"]
        except httpx.TimeoutException as exc:
            if opened:
                raise fail("stream_interrupted", str(exc)) from exc
            raise fail("upstream_timeout", str(exc)) from exc
        except httpx.HTTPError as exc:
            if opened:
                raise fail("stream_interrupted", str(exc)) from exc
            raise fail("upstream_unreachable", str(exc)) from exc
        if not finished:
            raise fail("stream_interrupted")
