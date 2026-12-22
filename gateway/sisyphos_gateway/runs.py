"""Run model generations independently of the phone's connection (spec §5.3)."""

import asyncio
import hashlib
import json
import logging
import sqlite3
import time
import weakref
from pathlib import Path
from urllib.parse import urlsplit

from .errors import ApiError
from .gate import ModelGate
from .prompt import Attachment, build_messages, fit_sources, source_budget
from .store import DEFAULT_TITLE, TERMINAL_RUN_STATES
from .upstream import UpstreamError

LOG = logging.getLogger(__name__)
FLUSH_SECONDS = 0.1
HISTORY_LIMIT = 200
TITLE_CHARS = 60
RESTARTED = ("gateway_restarted", "Gateway yeniden başladığı için cevap yarıda kaldı.")
CANCELLED = ("cancelled", "İptal edildi.")
EMPTY_AFTER_REASONING = "Model yalnızca düşünme metni üretti, cevap boş kaldı."
EMPTY = "Model boş cevap döndürdü."


def title_from(text: str) -> str:
    line = " ".join(text.split())
    return line if len(line) <= TITLE_CHARS else line[: TITLE_CHARS - 1].rstrip() + "…"


def request_hash(conversation_id: str, text: str, model: str | None, web: bool, attachments: list[str],
                 tools: bool = False) -> str:
    """Fingerprint of everything a send request asks for; a replay must match it exactly.

    `tools` enters only when true, so the fingerprint of a request without tools never changed (plan P4a T14).
    """
    fields = {"conversation_id": conversation_id, "text": text, "model": model, "web": bool(web),
              "attachments": list(attachments)}
    if tools:
        fields["tools"] = True
    canonical = json.dumps(fields, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(canonical.encode()).hexdigest()


def answered_turns(messages: list[dict]) -> list[dict]:
    """Keep only user messages directly followed by a finished, non-empty assistant reply, and that reply."""
    kept = []
    for user, reply in zip(messages, messages[1:]):
        if (user["role"] == "user" and reply["role"] == "assistant" and reply["status"] == "done"
                and reply["text"].strip()):
            kept.extend((user, reply))
    return kept


class RunManager:
    def __init__(self, *, store, bus, upstream, catalog, settings, search):
        self._store = store
        self._bus = bus
        self._upstream = upstream
        self._catalog = catalog
        self._settings = settings
        self._search = search
        self.gate = ModelGate(per_model=2)
        self._tasks: dict[str, tuple[asyncio.Task, str]] = {}  # run id -> (task, conversation id)
        self._conversation_locks: weakref.WeakValueDictionary = weakref.WeakValueDictionary()
        self._closing = False
        self._settling: set[asyncio.Task] = set()  # strong references to fire-and-forget state publishes

    @property
    def active_count(self) -> int:
        return len(self._tasks)

    def recover(self) -> None:
        for run in self._store.interrupted_runs():
            self._finish(run, "error", *RESTARTED)

    async def submit(self, *, conversation: dict, device: dict, client_msg_id: str, text: str,
                     model: str | None, web: bool, attachment_ids: list[str],
                     tools: bool = False) -> dict:
        """Create the turn. Returns {run_id, user_message_id, assistant_message_id}."""
        fingerprint = request_hash(conversation["id"], text, model, web, attachment_ids, tools)
        replayed = self.replay(conversation["id"], device, client_msg_id, fingerprint, text)
        if replayed:
            return replayed
        if model is not None and not await self._catalog.exists(model):
            raise ApiError(404, "model_not_found", "Model bulunamadı.")
        uploads = [self._owned_upload(upload_id, device) for upload_id in attachment_ids]
        chosen, switched = self._catalog.choose(model or conversation["model"],
                                                any(u["kind"] == "image" for u in uploads))
        title = title_from(text) if conversation["title"] == DEFAULT_TITLE else None
        try:
            with self._store.transaction():
                if self._store.get_conversation(conversation["id"]) is None:  # deleted while we awaited
                    raise ApiError(404, "conversation_not_found", "Sohbet bulunamadı.")
                user = self._store.add_message(conversation["id"], "user", text, model=chosen,
                                               attachments=[u["id"] for u in uploads], device_id=device["id"],
                                               client_msg_id=client_msg_id, request_hash=fingerprint,
                                               tainted=bool(uploads))
                assistant = self._store.add_message(conversation["id"], "assistant", "", model=chosen,
                                                    status="pending")
                run = self._store.create_run(conversation_id=conversation["id"], user_message_id=user["id"],
                                             assistant_message_id=assistant["id"], model=chosen, web=web, tools=tools,
                                             device_id=device["id"])
                self._store.update_conversation(conversation["id"], title=title)
        except sqlite3.IntegrityError:
            # A concurrent request with the same client_msg_id committed first (we awaited above).
            replayed = self.replay(conversation["id"], device, client_msg_id, fingerprint, text)
            if replayed:
                return replayed
            raise
        self._bus.publish("conversation.updated", {"conversation_id": conversation["id"]})
        task = asyncio.create_task(self._execute(run, switched))
        self._tasks[run["id"]] = (task, conversation["id"])
        task.add_done_callback(lambda done, run=run: self._task_done(run, done))
        return self._ids(run)

    def cancel(self, run_id: str) -> bool:
        entry = self._tasks.get(run_id)
        if entry is None:
            return False
        entry[0].cancel()
        return True

    def cancel_conversation(self, conversation_id: str) -> int:
        """Cancel every active run of a conversation. Returns how many were cancelled."""
        targets = [task for task, owner in self._tasks.values() if owner == conversation_id]
        for task in targets:
            task.cancel()
        return len(targets)

    async def shutdown(self) -> None:
        self._closing = True
        tasks = [task for task, _ in self._tasks.values()]
        for task in tasks:
            task.cancel()
        settling = list(self._settling)
        for task in settling:
            task.cancel()
        await asyncio.gather(*tasks, *settling, return_exceptions=True)

    def view(self, run: dict) -> dict:
        message = self._store.get_message(run["assistant_message_id"])
        error = {"code": run["error_code"], "message": run["error_message"]} if run["error_code"] else None
        return {"id": run["id"], "conversation_id": run["conversation_id"], "user_message_id": run["user_message_id"],
                "assistant_message_id": run["assistant_message_id"], "model": run["model"], "state": run["state"],
                "stage": run["stage"], "text_so_far": message["text"], "text_length": len(message["text"]),
                "finish_reason": run["finish_reason"], "sources": message["sources"], "error": error}

    @staticmethod
    def _ids(run: dict) -> dict:
        return {"run_id": run["id"], "user_message_id": run["user_message_id"],
                "assistant_message_id": run["assistant_message_id"]}

    def replay(self, conversation_id: str, device: dict, client_msg_id: str, fingerprint: str,
               text: str | None = None) -> dict | None:
        """The original ids of an already accepted client_msg_id, even if its conversation is gone since.

        A stored NULL hash (a message from before hashes existed) is compared by conversation and `text`;
        without `text` such a replay is left undecided (None) for submit() to settle.
        """
        existing = self._store.find_message_by_client_id(device["id"], client_msg_id)
        if existing is None:
            return None
        if existing["request_hash"] is None:  # stored before request hashes existed: compare what we have
            if text is None:
                return None  # the caller cannot compare text; submit() replays again with it
            same = existing["conversation_id"] == conversation_id and existing["text"] == text
        else:
            same = existing["conversation_id"] == conversation_id and existing["request_hash"] == fingerprint
        if not same:
            raise ApiError(409, "idempotency_conflict", "Bu mesaj kimliği başka bir mesaj için kullanılmış.")
        return self._ids(self._store.run_for_user_message(existing["id"]))

    def _owned_upload(self, upload_id: str, device: dict) -> dict:
        upload = self._store.get_upload(upload_id)
        if upload is None or upload["device_id"] != device["id"]:
            raise ApiError(404, "upload_not_found", "Ek bulunamadı.")
        return upload

    def _task_done(self, run: dict, task: asyncio.Task) -> None:
        self._tasks.pop(run["id"], None)
        if task.cancelled():
            # Also covers a task cancelled before its first step, when _execute never ran.
            # _finish is a no-op if _execute already recorded the outcome.
            if self._closing:
                self._finish(run, "error", *RESTARTED)
            else:
                self._finish(run, "cancelled", *CANCELLED)
            return
        error = task.exception()
        if error is None:
            return
        LOG.error("run %s task failed", run["id"], exc_info=error)
        try:
            self._finish(run, "error", "internal_error", "Beklenmeyen bir hata oluştu.")
        except Exception:
            LOG.exception("run %s could not be marked failed", run["id"])

    async def _execute(self, run: dict, switched: bool) -> None:
        progress = {"text": "", "tainted": False, "sensitive": False}
        watcher = None
        loading_since = None

        def owns_load() -> bool:
            """This run started a cold load and the phone has not been told the model is ready."""
            return loading_since is not None and not progress.get("ready")

        try:
            self._status(run, "queued", f"Fotoğraf için {run['model']} kullanılacak." if switched else "")
            lock = self._conversation_locks.setdefault(run["conversation_id"], asyncio.Lock())
            async with lock, self.gate.slot(run["model"]):
                if await self._model_state(run["model"]) not in ("ready", "unknown"):
                    loading_since = time.time()
                    self._status(run, "loading_model", "Model yükleniyor.")
                    self._model_state_event(run["model"], "loading")
                    watcher = asyncio.create_task(self._catalog.watch_loading(self._bus, run["model"], loading_since))
                    watcher.add_done_callback(self._watcher_done)
                messages = await self._first_prompt(run, progress)
                info = await self._generate(run, messages, progress, watcher)
            if not progress["text"].strip():
                raise UpstreamError("empty_completion", EMPTY_AFTER_REASONING if info["reasoning"] else EMPTY)
            self._finish(run, "done", text=progress["text"], usage=info["usage"],
                         finish_reason=info.get("finish_reason"), **self._marks(progress))
        except asyncio.CancelledError:
            if self._closing:
                self._finish(run, "error", *RESTARTED, text=progress["text"], **self._marks(progress))
            else:
                self._finish(run, "cancelled", *CANCELLED, text=progress["text"], **self._marks(progress))
                if owns_load():
                    # This task is being cancelled, so do not await here: publish from a detached task.
                    self._start_true_state(run["model"])
            raise
        except (UpstreamError, ApiError) as exc:
            code = exc.code
            if (code == "model_error" and loading_since is not None and not progress["text"]
                    and not progress.get("ready")
                    and await self._catalog.load_failed_since(run["model"], loading_since)):
                code = "model_load_failed"
            if code == "model_load_failed":
                self._model_state_event(run["model"], "failed", exc.message)
            self._finish(run, "error", code, exc.message, text=progress["text"], **self._marks(progress))
            if code != "model_load_failed" and owns_load():
                self._start_true_state(run["model"])
        except Exception:
            LOG.exception("run %s failed", run["id"])
            self._finish(run, "error", "internal_error", "Beklenmeyen bir hata oluştu.", text=progress["text"],
                         **self._marks(progress))
            if owns_load():
                self._start_true_state(run["model"])
        finally:
            if watcher is not None:
                watcher.cancel()

    async def _first_prompt(self, run: dict, progress: dict) -> list[dict]:
        """History, web sources and attachments of the run's first model turn. Also settles the run's taint (T12)
        and sensitive origin (T13) from what enters the context."""
        user = self._store.get_message(run["user_message_id"])
        history = answered_turns(self._store.list_messages(run["conversation_id"], before=user["id"],
                                                           limit=HISTORY_LIMIT))
        progress["tainted"] = bool(run["web"] or user["tainted"] or any(m["tainted"] for m in history))
        progress["sensitive"] = any(m["sensitive_origin"] for m in history)
        searchable = [m for m in history if not m["sensitive_origin"]]  # phone data never reaches SearXNG (§11.4)
        sources = await self._gather_sources(run, user, searchable) if run["web"] else []
        attachments = [self._attachment(upload_id) for upload_id in user["attachments"]]
        if sources:
            sources = fit_sources(sources, source_budget(user["text"], attachments))
        messages = build_messages(history, user["text"], attachments, sources)
        if sources:  # only what the model sees, and only once the prompt could be built
            self._publish_sources(run, sources)
        return messages

    @staticmethod
    def _marks(progress: dict) -> dict:
        return {"tainted": progress.get("tainted", False), "sensitive_origin": progress.get("sensitive", False)}

    def _model_state_event(self, model: str, state: str, message: str | None = None) -> None:
        data = {"name": model, "state": state}
        if message is not None:
            data["message"] = message
        self._bus.publish("model.state", data)

    def _start_true_state(self, model: str) -> None:
        """Detached, so a finished run never waits on a model that is still loading."""
        if self._closing:  # the upstream client is closing
            return
        task = asyncio.create_task(self._publish_true_state(model))
        self._settling.add(task)
        task.add_done_callback(self._settling.discard)

    async def _publish_true_state(self, model: str) -> None:
        """After a run that owned a cold load ended without `ready`, tell the phone what the panel reports.

        A model that is still `loading` is followed until it settles."""
        try:
            state = await self._catalog.state_of(model)
            self._model_state_event(model, state)
            if state == "loading":
                await self._catalog.settle(self._bus, model)
        except Exception:
            LOG.exception("could not publish the state of %s", model)

    @staticmethod
    def _watcher_done(task: asyncio.Task) -> None:
        if not task.cancelled() and task.exception() is not None:
            LOG.error("loading watcher failed", exc_info=task.exception())

    async def _model_state(self, model: str) -> str:
        try:
            return (await self._upstream.status()).get(model, "unknown")
        except UpstreamError:
            return "unknown"

    async def _gather_sources(self, run: dict, user: dict, history: list[dict]):
        try:
            sources = await self._search.gather(user["text"], history, run["model"],
                                                lambda stage, detail="": self._status(run, stage, detail))
        except Exception:
            LOG.exception("run %s: web search failed, answering without sources", run["id"])
            self._status(run, "searching", "Web araması yapılamadı, cevap web olmadan üretiliyor.")
            return []
        return sources

    def _publish_sources(self, run: dict, sources) -> None:
        views = [{"n": s.n, "title": s.title, "url": s.url, "domain": urlsplit(s.url).hostname or "",
                  "published": s.published, "read_status": s.read_status} for s in sources]
        self._store.update_message(run["assistant_message_id"], sources=views)
        self._bus.publish("run.sources", {**self._event_ids(run), "sources": views})

    def _attachment(self, upload_id: str) -> Attachment:
        upload = self._store.get_upload(upload_id)
        image = Path(upload["path"]).read_bytes() if upload["kind"] == "image" else None
        return Attachment(kind=upload["kind"], name=upload["meta"].get("name", "dosya"), text=upload["text"],
                          image=image)

    async def _generate(self, run: dict, messages: list[dict], progress: dict, watcher) -> dict:
        """Stream the answer into progress["text"]. Returns the stream info (usage, finish_reason, reasoning).

        progress["text"] only ever holds text that was flushed, i.e. saved and published as run.delta.
        """
        limit = self._settings.busy_retry_limit
        for attempt in range(limit + 1):
            info, buffer = {}, ""
            if watcher is None:
                self._status(run, "generating", "")
            last_flush = time.monotonic()
            try:
                async for piece in self._upstream.chat_stream(
                        {"model": run["model"], "messages": messages}, info,
                        on_open=lambda: self._stream_opened(run, progress, watcher)):
                    buffer += piece
                    now = time.monotonic()
                    if now - last_flush >= FLUSH_SECONDS:
                        pending, buffer = buffer, ""
                        self._flush(run, progress, pending)
                        last_flush = now
                if buffer:
                    pending, buffer = buffer, ""
                    self._flush(run, progress, pending)
                return info
            except BaseException as exc:  # includes CancelledError
                if buffer:
                    pending, buffer = buffer, ""
                    self._flush(run, progress, pending)  # the phone must see exactly the text that is saved
                if not isinstance(exc, UpstreamError):
                    raise
                if exc.code != "upstream_busy" or progress["text"] or attempt == limit:
                    raise
                self._status(run, "queued", "Model sunucusu dolu, yeniden denenecek.")
                await asyncio.sleep(self._settings.busy_retry_seconds)
        raise AssertionError("unreachable")

    def _stream_opened(self, run: dict, progress: dict, watcher) -> None:
        """llama-swap holds the request until the model is up, so an opened stream means it is ready."""
        if watcher is None or progress.get("ready"):
            return
        watcher.cancel()
        progress["ready"] = True
        self._model_state_event(run["model"], "ready")
        self._status(run, "generating", "")

    def _status(self, run: dict, stage: str, detail: str) -> None:
        self._store.update_run(run["id"], state="queued" if stage == "queued" else "running", stage=stage)
        self._bus.publish("run.status", {**self._event_ids(run), "stage": stage, "detail": detail})

    @staticmethod
    def _event_ids(run: dict) -> dict:
        return {"run_id": run["id"], "assistant_message_id": run["assistant_message_id"]}

    def _flush(self, run: dict, progress: dict, text: str) -> None:
        """Save the text and log its run.delta in one transaction, then fan the event out."""
        offset = len(progress["text"])
        total = progress["text"] + text
        with self._store.transaction():
            self._store.update_message(run["assistant_message_id"], text=total)
            event = self._store.append_event("run.delta", {**self._event_ids(run), "offset": offset, "text": text})
        progress["text"] = total
        self._bus.deliver(event)

    def _finish(self, run: dict, state: str, code: str | None = None, message: str | None = None, *,
                text: str | None = None, usage: dict | None = None,
                finish_reason: str | None = None, tainted: bool = False,
                sensitive_origin: bool = False) -> None:
        """Record a terminal state and its event in one transaction. Later calls for the same run do nothing."""
        with self._store.transaction():
            current = self._store.get_run(run["id"])
            if current is None or current["state"] in TERMINAL_RUN_STATES:
                return
            self._store.update_message(run["assistant_message_id"], text=text, status=state,
                                       tainted=tainted or None, sensitive_origin=sensitive_origin or None)
            self._store.update_run(run["id"], state=state, stage=state, error_code=code, error_message=message,
                                   usage=usage, finish_reason=finish_reason, finished=True)
            ids = self._event_ids(run)
            if state == "done":
                event = self._store.append_event("run.done", {**ids, "usage": usage, "finish_reason": finish_reason})
            else:
                event = self._store.append_event("run.error", {**ids, "code": code, "message": message})
        self._bus.deliver(event)
