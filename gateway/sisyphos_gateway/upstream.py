"""The only client of the panel/gateway on 127.0.0.1:11435 (spec §3, §6)."""

import json
from collections.abc import AsyncIterator

import httpx

UNREACHABLE = "Sisyphos paneline (11435) ulaşılamıyor."
STATE_ALIASES = {"running": "ready"}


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
    return STATE_ALIASES.get(state, state)


def error_message(text: str) -> str:
    try:
        data = json.loads(text)
    except ValueError:
        return text[:500]
    if isinstance(data, dict):
        error = data.get("error")
        if isinstance(error, dict) and error.get("message"):
            return str(error["message"])[:500]
        if data.get("detail"):
            return str(data["detail"])[:500]
    return text[:500]


def classify(status: int, headers, text: str) -> UpstreamError:
    """Only the panel's own pool-full answer (503 + Retry-After) is worth retrying."""
    if status == 503 and headers.get("retry-after"):
        return UpstreamError("upstream_busy", "Model sunucusu dolu.", status)
    if status == 504:
        return UpstreamError("upstream_timeout", "Model sunucusu zaman aşımına uğradı.", status)
    return UpstreamError("model_error", error_message(text), status)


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
            raise UpstreamError("upstream_unreachable", UNREACHABLE) from exc
        if response.status_code >= 400:
            raise UpstreamError("upstream_error", error_message(response.text), response.status_code)
        try:
            return response.json()
        except ValueError as exc:
            raise UpstreamError("upstream_error", f"{path} geçersiz yanıt verdi.") from exc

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
            raise UpstreamError("upstream_unreachable", UNREACHABLE) from exc
        if response.status_code >= 400:
            raise UpstreamError("model_action_failed", error_message(response.text), response.status_code)

    async def chat_stream(self, payload: dict, info: dict) -> AsyncIterator[str]:
        """Yield the answer's content pieces of a streamed chat completion.

        Fills `info` with `usage` (may stay None), `finish_reason` and `reasoning` (whether thinking
        text was seen). Raises UpstreamError("stream_interrupted") if the stream ends without
        `[DONE]` or a finish_reason.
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
                opened = True
                async for line in response.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if data == "[DONE]":
                        finished = True
                        break
                    try:
                        chunk = json.loads(data)
                    except ValueError:
                        continue
                    if not isinstance(chunk, dict):
                        continue
                    if chunk.get("error"):
                        error = chunk["error"]
                        message = error.get("message", error) if isinstance(error, dict) else error
                        raise UpstreamError("model_error", str(message)[:500])
                    if chunk.get("usage"):
                        info["usage"] = chunk["usage"]
                    for choice in chunk.get("choices") or []:
                        delta = choice.get("delta") or {}
                        if delta.get("reasoning_content") or delta.get("reasoning"):
                            info["reasoning"] = True
                        if choice.get("finish_reason"):
                            info["finish_reason"] = choice["finish_reason"]
                            finished = True
                        if delta.get("content"):
                            yield delta["content"]
        except httpx.TimeoutException as exc:
            if opened:
                raise UpstreamError("stream_interrupted", "Model akışı yarıda kesildi.") from exc
            raise UpstreamError("upstream_timeout", "Model sunucusu zaman aşımına uğradı.") from exc
        except httpx.HTTPError as exc:
            if opened:
                raise UpstreamError("stream_interrupted", "Model akışı yarıda kesildi.") from exc
            raise UpstreamError("upstream_unreachable", UNREACHABLE) from exc
        if not finished:
            raise UpstreamError("stream_interrupted", "Model akışı yarıda kesildi.")
