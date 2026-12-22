import asyncio
import json

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse


def sse(data: dict) -> str:
    return "data: " + json.dumps(data) + "\n\n"


class FakeUpstream:
    """In-process stand-in for the panel on 11435. Tests mutate its attributes."""

    def __init__(self):
        self.models = [
            {"name": "muse-fast", "backend": "vllm", "embeddings": False},
            {"name": "qwen3.8-27b", "backend": "vllm", "embeddings": False},
            {"name": "embedding-gemma2", "backend": "llama-server", "embeddings": True},
        ]
        self.states = {"muse-fast": "ready", "qwen3.8-27b": "unloaded", "embedding-gemma2": "unloaded"}
        self.tuning: dict[str, dict] = {}
        self.reasoning: list[str] = []
        self.reply = ["Mer", "haba", "!"]
        self.cut_after: int | None = None  # end the stream after this many content pieces, with no finish
        self.delay = 0.0
        self.finish_reason = "stop"
        self.garbage_after: int | None = None  # emit one non-JSON data line after this many content pieces
        self.busy_times = 0
        self.fail_with: tuple[int, str] | None = None
        self.context_chars: int | None = None  # a longer request is refused with 400, as vLLM and llama.cpp do
        self.online = True
        self.action_fail_status: int | None = None  # opt-in: model actions answer this status, state untouched
        self.fail_paths: set[str] = set()  # paths that answer 503 even when online
        self.gpus = [{"index": "0", "uuid": "GPU-0", "name": "NVIDIA GeForce RTX 3090", "used": "1730",
                      "total": "24576", "utilization": "3", "temperature": "43", "power": "25.5"}]
        self.loading_items: list[dict] = []
        self.requests: list[dict] = []
        self.raw_requests: list[bytes] = []
        self.turns: list[list[dict]] = []  # scripted streams, one per chat request
        self.actions: list[tuple[str, str]] = []
        self.app = self._build()

    def _build(self) -> FastAPI:
        app = FastAPI()

        @app.get("/api/status")
        async def status():
            if "/api/status" in self.fail_paths:
                return JSONResponse({"detail": "down"}, 503)
            if not self.online:
                return JSONResponse({"detail": "llama-swap servisine erişilemiyor."}, 503)
            return {name: {"value": state} for name, state in self.states.items()}

        @app.get("/api/overview")
        async def overview():
            if "/api/overview" in self.fail_paths:
                return JSONResponse({"detail": "down"}, 503)
            if not self.online:
                return JSONResponse({"detail": "down"}, 503)
            active = [{"model": name, "state": state} for name, state in self.states.items() if state == "ready"]
            return {"gpus": self.gpus, "active": active, "sampled_at": 0}

        @app.get("/api/loading")
        async def loading():
            if "/api/loading" in self.fail_paths:
                return JSONResponse({"detail": "down"}, 503)
            return {"online": self.online, "items": self.loading_items}

        @app.get("/api/config")
        async def config():
            return {"models": self.models}

        @app.get("/api/tuning")
        async def tuning(model: str):
            return self.tuning.get(model, {})

        @app.post("/api/models/{action}")
        async def model_action(action: str, request: Request):
            if request.headers.get("x-llama-swap-admin") != "1":
                return JSONResponse({"detail": "Yönetim isteği doğrulanamadı."}, 403)
            model = (await request.json())["model"]
            self.actions.append((action, model))
            if self.action_fail_status:
                return JSONResponse({"detail": "timeout"}, self.action_fail_status)
            self.states[model] = "ready" if action == "load" else "unloaded"
            return {"ok": True}

        @app.post("/v1/chat/completions")
        async def chat(request: Request):
            raw = await request.body()
            self.raw_requests.append(raw)  # the exact bytes, for the golden tests (plan P4a T15)
            body = json.loads(raw)
            self.requests.append(body)
            if self.busy_times > 0:
                self.busy_times -= 1
                return JSONResponse({"error": {"message": "İstek kapasitesi dolu."}}, 503, headers={"Retry-After": "5"})
            if self.fail_with:
                status, message = self.fail_with
                return JSONResponse({"error": {"message": message}}, status)

            if self.context_chars is not None and len(json.dumps(body["messages"])) > self.context_chars:
                return JSONResponse({"error": {"message": "maximum context length exceeded"}}, 400)

            if self.turns:
                script = self.turns.pop(0)

                async def scripted():
                    for chunk in script:
                        yield sse(chunk)
                    yield "data: [DONE]\n\n"

                return StreamingResponse(scripted(), media_type="text/event-stream")

            async def stream():
                for piece in self.reasoning:
                    yield sse({"choices": [{"delta": {"reasoning_content": piece}}]})
                for index, piece in enumerate(self.reply):
                    if self.cut_after is not None and index == self.cut_after:
                        return
                    if self.garbage_after is not None and index == self.garbage_after:
                        yield "data: {not json\n\n"
                    if self.delay:
                        await asyncio.sleep(self.delay)
                    yield sse({"choices": [{"delta": {"content": piece}}]})
                if self.garbage_after is not None and self.garbage_after >= len(self.reply):
                    yield "data: {not json\n\n"
                yield sse({"choices": [{"delta": {}, "finish_reason": self.finish_reason}]})
                yield sse({"choices": [], "usage": {"prompt_tokens": 10, "completion_tokens": len(self.reply)}})
                yield "data: [DONE]\n\n"

            return StreamingResponse(stream(), media_type="text/event-stream")

        return app
