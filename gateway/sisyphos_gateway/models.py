"""Model capability registry, model DTOs and the loading-stage relay (spec §6)."""

import asyncio
import copy
import json
import logging
from dataclasses import dataclass, field
from pathlib import Path

import yaml

from .errors import ApiError
from .upstream import UpstreamError

LOADING_POLL_SECONDS = 1.0
LOADING_WATCH_LIMIT_SECONDS = 1800
LOADING_TERMINAL = ("ready", "failed", "stopped")
LOADING_STATES = {"starting": "loading", "ready": "ready", "failed": "failed", "stopped": "unloaded"}
CLOCK_SLACK_SECONDS = 2.0  # the panel stamps started_at on the same host, after our request


def loading_state(raw) -> str:
    """The contract's name for a panel loading-job state."""
    return LOADING_STATES.get(raw, "unknown")


LOG = logging.getLogger(__name__)


@dataclass(frozen=True)
class Capabilities:
    default_text: str
    default_vision: str | None
    vision: dict[str, bool]  # vision-capable model -> verified with a real photo on this server
    quick: dict[str, dict] = field(default_factory=dict)  # model -> extra payload keys for short, no-thinking calls
    tools: dict[str, bool] = field(default_factory=dict)  # tool-capable model -> tool calls verified live (T16)

    def quick_options(self, name: str) -> dict:
        """Payload keys that make `name` answer briefly without thinking (a copy; {} for unknown models)."""
        return copy.deepcopy(self.quick.get(name, {}))


def _quick_options(name: str, value) -> dict:
    """Only `chat_template_kwargs` (a mapping) is passed on; any other key is ignored with a warning."""
    if not isinstance(value, dict):
        raise ValueError(f"models.{name}.quick must be a mapping")
    kept = {}
    for key, item in value.items():
        if key == "chat_template_kwargs" and isinstance(item, dict):
            kept[key] = item
        else:
            LOG.warning("models.%s.quick: ignoring %r (only a chat_template_kwargs mapping is allowed)", name, key)
    json.dumps(kept)  # must be usable in a request body
    return kept


def load_capabilities(path: Path) -> Capabilities:
    data = yaml.safe_load(path.read_text()) or {}
    entries = data.get("models") or {}
    vision = {name: bool(entry.get("verified", False))
              for name, entry in entries.items() if entry and entry.get("vision")}
    quick = {name: _quick_options(name, entry["quick"])
             for name, entry in entries.items() if entry and "quick" in entry}
    tools = {name: bool(entry.get("tools_verified", False))
             for name, entry in entries.items() if entry and entry.get("tools")}
    return Capabilities(default_text=data["default_text"], default_vision=data.get("default_vision"), vision=vision,
                        quick=quick, tools=tools)


class ModelCatalog:
    def __init__(self, upstream, capabilities: Capabilities):
        self._upstream = upstream
        self.capabilities = capabilities

    def supports_tools(self, name: str) -> bool:
        return name in self.capabilities.tools

    def supports_vision(self, name: str) -> bool:
        return name in self.capabilities.vision

    async def list(self) -> list[dict]:
        models, states, loading = await asyncio.gather(
            self._upstream.config_models(), self._upstream.status(), self._upstream.loading())
        jobs = {item["model"]: item for item in loading.get("items", [])}
        visible = [model for model in models if not model["embeddings"]]
        items = []
        for model in visible:
            name = model["name"]
            job = jobs.get(name)
            items.append({
                "name": name,
                "backend": model["backend"],
                "capabilities": {"text": True, "vision": name in self.capabilities.vision,
                                 "tools": name in self.capabilities.tools},
                "verified": self.capabilities.vision.get(name, False),
                "tools_verified": self.capabilities.tools.get(name, False),
                "state": states.get(name, "unknown"),
                "tuning_active": model["tuned"],
                "loading": {"stage": job["stage"], "elapsed_s": job["elapsed_s"]}
                if job and job["state"] == "starting" else None,
            })
        return items

    async def context(self, name: str) -> int | None:
        """How many tokens one request may use, prompt and answer together; None when the model's settings do not say."""
        try:
            fields = next((m["fields"] for m in await self._upstream.config_models() if m["name"] == name), {})
            # llama-server shares its context out among the requests it can answer at once.
            tokens = int(fields.get("max-model-len") or int(fields["context"]) // int(fields.get("parallel") or 1))
        except (UpstreamError, KeyError, ValueError, ZeroDivisionError):
            return None
        return tokens if tokens > 0 else None

    async def state_of(self, name: str) -> str:
        """The panel's current state of a model (ready, unloaded, ...); "unknown" if it cannot be read."""
        try:
            return (await self._upstream.status()).get(name, "unknown")
        except UpstreamError:
            return "unknown"

    async def is_ready(self, name: str) -> bool:
        """Whether a request for `name` would not trigger a cold load. Same rule as the run's loading_model stage:
        anything but a known not-ready state counts as ready."""
        return await self.state_of(name) in ("ready", "unknown")

    async def settle(self, bus, name: str, *, timeout_s: float = 1800.0, interval_s: float = 2.0) -> None:
        """Follow a model the panel reports as `loading` and publish exactly one `model.state` when it settles.

        The caller has already published `loading`, so it is never repeated here. `unknown` is published if
        the deadline passes while the model is still loading. Raises nothing but CancelledError.
        """
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout_s
        try:
            state = await self.state_of(name)
            while state == "loading" and loop.time() < deadline:
                await asyncio.sleep(interval_s)
                state = await self.state_of(name)
            bus.publish("model.state", {"name": name, "state": "unknown" if state == "loading" else state})
        except Exception:
            LOG.exception("could not settle the state of %s", name)

    async def exists(self, name: str) -> bool:
        return any(m["name"] == name and not m["embeddings"] for m in await self._upstream.config_models())

    def choose(self, requested: str | None, has_image: bool, history_image: bool = False) -> tuple[str, bool]:
        """Model for a message, and whether it was switched to see a photo: one attached to the message, or one of
        the last turns (`history_image`). Without a vision model only an attached photo is refused; an old one is
        dropped."""
        model = requested or self.capabilities.default_text
        if (has_image or history_image) and model not in self.capabilities.vision:
            if not self.capabilities.default_vision:
                if not has_image:
                    return model, False
                raise ApiError(422, "no_vision_model", "Fotoğrafları anlayabilen bir model tanımlı değil.")
            return self.capabilities.default_vision, True
        return model, False

    async def _job(self, name: str, since: float) -> dict | None:
        """The panel's loading record for a load of `name` that began at or after `since`."""
        try:
            items = (await self._upstream.loading()).get("items", [])
        except UpstreamError:
            return None
        return next((item for item in items if item["model"] == name
                     and float(item.get("started_at") or 0) >= since - CLOCK_SLACK_SECONDS), None)

    async def watch_loading(self, bus, name: str, since: float) -> str | None:
        """Publish `model.loading` on each stage change of the load that began at `since`.

        Returns its terminal state (ready/failed/stopped), or None if it never finished in time.
        """
        loop = asyncio.get_running_loop()
        deadline = loop.time() + LOADING_WATCH_LIMIT_SECONDS
        last = None
        while loop.time() < deadline:
            job = await self._job(name, since)
            if job is not None:
                current = (job["state"], job["stage"])
                if current != last:
                    last = current
                    bus.publish("model.loading", {"name": name, "state": loading_state(job["state"]),
                                                  "stage": job["stage"],
                                                  "elapsed_s": job["elapsed_s"]})
                if job["state"] in LOADING_TERMINAL:
                    return job["state"]
            await asyncio.sleep(LOADING_POLL_SECONDS)
        return None

    async def load_failed_since(self, name: str, since: float, attempts: int = 3) -> bool:
        """Whether the panel recorded a failed start of `name` after `since`. It notices within about 1 s."""
        for attempt in range(attempts):
            job = await self._job(name, since)
            if job is not None and job["state"] in LOADING_TERMINAL:
                return job["state"] == "failed"
            if attempt < attempts - 1:
                await asyncio.sleep(LOADING_POLL_SECONDS)
        return False
