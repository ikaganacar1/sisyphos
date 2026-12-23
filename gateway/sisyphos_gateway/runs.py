"""Run model generations independently of the phone's connection (spec §5.3)."""

import asyncio
import hashlib
import json
import logging
import sqlite3
import time
import weakref
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlsplit

from .device_tools import DeviceTools
from .doctor import client as doctor
from .doctor.ask import chat_section, chat_section_without_report
from .errors import ApiError
from .gate import ModelGate
from .ids import new_id
from .prompt import MAX_IMAGES, Attachment, budget_for, build_messages, fit_sources, source_budget
from .serverrun import NO_SERVER_TOOLS, READING, describe, health, no_health
from .store import DEFAULT_TITLE, TERMINAL_RUN_STATES, iso, utcnow
from .toolcalls import ToolCallAssembler, assistant_echo
from .toolrun import (LIMIT_EMPTY, NO_TOOL_MODEL, NO_TOOLS_OFFERED, QUEUED_DETAIL, RUNNING_DETAIL, WAITING_DETAIL,
                      Outcome, ToolBroker, ToolSession, model_content, proposal_view, reason_from,
                      strip_tool_markup, tool_message, with_final_rule)
from .tools import REGISTRY, bound_result, clean_result, summarize
from .upstream import UpstreamError

LOG = logging.getLogger(__name__)
FLUSH_SECONDS = 0.1
HISTORY_LIMIT = 200
IMAGE_TURNS = 4  # photos of the last answered turns keep going to the model, older ones are not sent
TITLE_CHARS = 60
RESTARTED = ("gateway_restarted", "Gateway yeniden başladığı için cevap yarıda kaldı.")
CANCELLED = ("cancelled", "İptal edildi.")
EMPTY_AFTER_REASONING = "Model yalnızca düşünme metni üretti, cevap boş kaldı."
EMPTY = "Model boş cevap döndürdü."
FILES_LEFT_OUT = "Önceki ekler sığmadı, cevap onlar olmadan üretiliyor."


def title_from(text: str) -> str:
    line = " ".join(text.split())
    return line if len(line) <= TITLE_CHARS else line[: TITLE_CHARS - 1].rstrip() + "…"


def request_hash(conversation_id: str, text: str, model: str | None, web: bool, attachments: list[str],
                 tools: bool = False, external: bool = False, server: bool = False) -> str:
    """Fingerprint of everything a send request asks for; a replay must match it exactly.

    `tools`, `external` and `server` enter only when true, so the fingerprint of a request without them never
    changed (plan P4a T14).
    """
    fields = {"conversation_id": conversation_id, "text": text, "model": model, "web": bool(web),
              "attachments": list(attachments)}
    if tools:
        fields["tools"] = True
    if external:
        fields["external"] = True
    if server:
        fields["server"] = True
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
    def __init__(self, *, store, bus, upstream, catalog, settings, search, device_tools=None):
        self._store = store
        self._bus = bus
        self._upstream = upstream
        self._catalog = catalog
        self._settings = settings
        self._search = search
        self._device_tools = device_tools or DeviceTools()
        self._broker = ToolBroker()
        self.gate = ModelGate(per_model=2)
        self._tasks: dict[str, tuple[asyncio.Task, str]] = {}  # run id -> (task, conversation id)
        self._conversation_locks: weakref.WeakValueDictionary = weakref.WeakValueDictionary()
        self._closing = False
        self._settling: set[asyncio.Task] = set()  # strong references to fire-and-forget state publishes

    @property
    def active_count(self) -> int:
        return len(self._tasks)

    def recover(self) -> None:
        for proposal in self._store.all_pending_proposals():  # nobody waits for them any more (spec §6)
            self._settle(proposal, "unavailable")
        for run in self._store.interrupted_runs():
            self._finish(run, "error", *RESTARTED)

    async def submit(self, *, conversation: dict, device: dict, client_msg_id: str, text: str,
                     model: str | None, web: bool, attachment_ids: list[str],
                     tools: bool = False, external: bool = False, server: bool = False) -> dict:
        """Create the turn. Returns {run_id, user_message_id, assistant_message_id}."""
        fingerprint = request_hash(conversation["id"], text, model, web, attachment_ids, tools, external, server)
        replayed = self.replay(conversation["id"], device, client_msg_id, fingerprint, text)
        if replayed:
            return replayed
        if model is not None and not await self._catalog.exists(model):
            raise ApiError(404, "model_not_found", "Model bulunamadı.")
        uploads = [self._owned_upload(upload_id, device) for upload_id in attachment_ids]
        seen = answered_turns(self._store.list_messages(conversation["id"], limit=HISTORY_LIMIT))
        chosen, switched = self._catalog.choose(
            model or conversation["model"],
            any(u["kind"] == "image" for u in uploads), bool(self._image_turns(seen)))
        title = title_from(text) if conversation["title"] == DEFAULT_TITLE else None
        try:
            with self._store.transaction():
                if self._store.get_conversation(conversation["id"]) is None:  # deleted while we awaited
                    raise ApiError(404, "conversation_not_found", "Sohbet bulunamadı.")
                user = self._store.add_message(conversation["id"], "user", text, model=chosen,
                                               attachments=[u["id"] for u in uploads], device_id=device["id"],
                                               client_msg_id=client_msg_id, request_hash=fingerprint,
                                               tainted=bool(uploads) or external)
                assistant = self._store.add_message(conversation["id"], "assistant", "", model=chosen,
                                                    status="pending")
                run = self._store.create_run(conversation_id=conversation["id"], user_message_id=user["id"],
                                             assistant_message_id=assistant["id"], model=chosen, web=web, tools=tools,
                                             server=server, device_id=device["id"])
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

    def cancel_conversation_proposals(self, conversation_id: str) -> int:
        """Settle the open proposals of a conversation that is going away as `cancelled`, so the phone is told now
        (the conversation's rows and events are scrubbed right after). Returns how many were settled."""
        return sum(self._settle(proposal, "cancelled")
                   for proposal in self._store.conversation_pending_proposals(conversation_id))

    async def shutdown(self) -> None:
        self._closing = True
        tasks = [task for task, _ in self._tasks.values()]
        for task in tasks:
            task.cancel()
        settling = list(self._settling)
        for task in settling:
            task.cancel()
        await asyncio.gather(*tasks, *settling, return_exceptions=True)

    def view(self, run: dict, device_id: str | None = None) -> dict:
        message = self._store.get_message(run["assistant_message_id"])
        error = {"code": run["error_code"], "message": run["error_message"]} if run["error_code"] else None
        mine = device_id is not None and device_id == run["device_id"]  # other devices never see proposals (T5)
        now = utcnow()  # the phone measures a proposal's remaining time against the gateway's clock, not its own
        pending = ([{**proposal_view(p, run["assistant_message_id"]), "server_time": now}
                    for p in self._store.pending_proposals(run["id"])] if mine else [])
        return {"id": run["id"], "conversation_id": run["conversation_id"], "user_message_id": run["user_message_id"],
                "assistant_message_id": run["assistant_message_id"], "model": run["model"], "state": run["state"],
                "stage": run["stage"], "text_so_far": message["text"], "text_length": len(message["text"]),
                "finish_reason": run["finish_reason"], "sources": message["sources"], "health": message["health"],
                "error": error,
                "pending_proposals": pending}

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
        load = {"since": None, "watcher": None}
        session = None  # set once opened; the error paths below save through it

        def owns_load() -> bool:
            """This run started a cold load and the phone has not been told the model is ready."""
            return load["since"] is not None and not progress.get("ready")

        try:
            notes = [f"Fotoğraf için {run['model']} kullanılacak."] if switched else []
            session = self._open_session(run, notes)
            self._status(run, "queued", " ".join(notes))
            lock = self._conversation_locks.setdefault(run["conversation_id"], asyncio.Lock())
            async with lock:  # held for the whole run, also while the phone decides (§11.6)
                # Before the gate: the report must not count this run's own model load (doctor spec, K2).
                report = await self._server_report(run, progress) if run["server"] else None
                if run["server"] and report is None:
                    session = session.without_server() if session is not None else None
                async with self.gate.slot(run["model"]):
                    watcher = await self._prepare_model(run, load, progress)
                    messages, without_files = await self._first_prompt(run, progress, session, report)
                    try:
                        info = await self._generate(run, messages, progress, watcher, session)
                    except UpstreamError as exc:
                        if exc.status != 400 or without_files is None or progress["text"]:
                            raise
                        # Most likely too long: the estimate is rough. Old files may not cost the owner this answer.
                        LOG.info("run %s: refused with the files of earlier turns, trying without them", run["id"])
                        self._status(run, "generating", FILES_LEFT_OUT)
                        if session is not None:
                            session.turns -= 1  # the refused turn was not one
                        messages = without_files()
                        info = await self._generate(run, messages, progress, watcher, session)
                    messages, info = await self._doctor_turns(run, messages, info, progress, session)
                while info["tool_calls"]:
                    # waiting_tool: the gate is free for other runs while the phone answers (§11.6)
                    messages = messages + await self._tool_turn(run, session, info, progress)
                    if not self.gate.free_for(run["model"]):  # the phone is no longer "waiting": say what is
                        self._status(run, "queued", QUEUED_DETAIL)
                    async with self.gate.slot(run["model"]):
                        watcher = await self._prepare_model(run, load, progress)
                        info = await self._generate(run, messages, progress, watcher, session)
                        messages, info = await self._doctor_turns(run, messages, info, progress, session)
            answer = self._answer(progress, session)
            # A tool run's earlier turns may have written a preamble; only the last turn can be the answer.
            last_turn = answer if session is None else strip_tool_markup(info["text"])
            if not last_turn.strip():
                if info.get("dropped") or (session is not None and info.get("final")):
                    raise UpstreamError("empty_completion", LIMIT_EMPTY)
                raise UpstreamError("empty_completion", EMPTY_AFTER_REASONING if info["reasoning"] else EMPTY)
            self._finish(run, "done", text=answer, usage=info["usage"],
                         finish_reason=info.get("finish_reason"), **self._marks(progress))
        except asyncio.CancelledError:
            saved = self._answer(progress, session)
            if self._closing:
                self._finish(run, "error", *RESTARTED, text=saved, **self._marks(progress))
            else:
                self._finish(run, "cancelled", *CANCELLED, text=saved, **self._marks(progress))
                if owns_load():
                    # This task is being cancelled, so do not await here: publish from a detached task.
                    self._start_true_state(run["model"])
            raise
        except (UpstreamError, ApiError) as exc:
            code = exc.code
            if (code == "model_error" and load["since"] is not None and not progress["text"]
                    and not progress.get("ready")
                    and await self._catalog.load_failed_since(run["model"], load["since"])):
                code = "model_load_failed"
            if code == "model_load_failed":
                self._model_state_event(run["model"], "failed", exc.message)
            self._finish(run, "error", code, exc.message, text=self._answer(progress, session),
                         **self._marks(progress))
            if code != "model_load_failed" and owns_load():
                self._start_true_state(run["model"])
        except Exception:
            LOG.exception("run %s failed", run["id"])
            self._finish(run, "error", "internal_error", "Beklenmeyen bir hata oluştu.",
                         text=self._answer(progress, session), **self._marks(progress))
            if owns_load():
                self._start_true_state(run["model"])
        finally:
            if load["watcher"] is not None:
                load["watcher"].cancel()

    def _open_session(self, run: dict, notes: list[str]) -> ToolSession | None:
        """The run's tools, fixed now (T4); None for a plain run, also when tools were asked for but cannot be had."""
        if not run["tools"] and not run["server"]:
            return None
        if not self._catalog.supports_tools(run["model"]):
            notes.extend([NO_TOOL_MODEL] * run["tools"] + [NO_SERVER_TOOLS] * run["server"])
            return None
        session = ToolSession.open(self._device_tools.offered(run["device_id"]) if run["tools"] else {},
                                   server=run["server"])
        if run["tools"] and (session is None or not session.has("phone")):
            notes.append(NO_TOOLS_OFFERED)
        return session

    async def _server_report(self, run: dict, progress: dict) -> dict | None:
        """The doctor's report for this question, saved with the answer and sent to the phone before any answer text.
        None when the doctor cannot be asked; that is saved as well, and the run goes on without it."""
        self._status(run, "reading", READING)
        try:
            report = await doctor.ask_report(self._settings.doctor_socket)
        except doctor.DoctorUnavailable as exc:
            LOG.warning("run %s: %s", run["id"], exc)
            self._publish_health(run, progress, no_health(str(exc)))
            return None
        # From the report on, not from the first tool result: others on this machine choose the names in it.
        progress["tainted"] = progress["sensitive"] = True
        self._publish_health(run, progress, health(report))
        return report

    def _publish_health(self, run: dict, progress: dict, value: dict) -> None:
        progress["health"] = value
        self._store.update_message(run["assistant_message_id"], health=value)
        self._bus.publish("run.health", {**self._event_ids(run), "health": value})

    async def _doctor_turns(self, run: dict, messages: list[dict], info: dict, progress: dict,
                            session: ToolSession | None) -> tuple[list[dict], dict]:
        """Turns that call only the doctor are answered at once and with the gate held: nobody has to decide, and the
        model stays loaded. Returns the prompt so far and the last turn's info."""
        while info["tool_calls"] and session.stays_here(info["tool_calls"]):
            messages = messages + await self._tool_turn(run, session, info, progress)
            info = await self._generate(run, messages, progress, None, session)
        return messages, info

    @staticmethod
    def _answer(progress: dict, session: ToolSession | None) -> str:
        """The text to save. A tool run's answer loses tool markup the model wrote as text (A1); the live deltas stay
        as they were and `run.done` makes the phone reload the saved text."""
        return progress["text"] if session is None else strip_tool_markup(progress["text"])

    async def _prepare_model(self, run: dict, load: dict, progress: dict):
        """Before every model turn, inside the gate: a cold model is announced and watched. The model can be swapped
        out while the run waits for the phone. Returns this turn's watcher, or None when the model is warm."""
        if await self._model_state(run["model"]) in ("ready", "unknown"):
            return None
        if load["watcher"] is not None:
            load["watcher"].cancel()
        load["since"] = time.time()
        progress["ready"] = False
        self._status(run, "loading_model", "Model yükleniyor.")
        self._model_state_event(run["model"], "loading")
        watcher = asyncio.create_task(self._catalog.watch_loading(self._bus, run["model"], load["since"]))
        watcher.add_done_callback(self._watcher_done)
        load["watcher"] = watcher
        return watcher

    async def _first_prompt(self, run: dict, progress: dict, session: ToolSession | None = None,
                            report: dict | None = None):
        """History, web sources and attachments of the run's first model turn. Also settles the run's taint (T12)
        and sensitive origin (T13) from what enters the context.

        Returns the messages and, when files of earlier turns are among them, a function that builds the same
        messages without those files (their documents become short notes); otherwise None."""
        user = self._store.get_message(run["user_message_id"])
        history = answered_turns(self._store.list_messages(run["conversation_id"], before=user["id"],
                                                           limit=HISTORY_LIMIT))
        progress["tainted"] = progress.get("tainted", False) or bool(run["web"] or user["tainted"] or any(m["tainted"] for m in history))
        progress["sensitive"] = progress.get("sensitive", False) or any(m["sensitive_origin"] for m in history)
        searchable = [m for m in history if not m["sensitive_origin"]]  # phone data never reaches SearXNG (§11.4)
        sources = await self._gather_sources(run, user, searchable) if run["web"] else []
        attachments = [self._attachment(upload_id) for upload_id in user["attachments"]]
        remembered = self._remembered(history, run["model"])
        phone, server = session is not None and session.has("phone"), ""
        if run["server"]:  # after the search: what the doctor says never enters a query (doctor spec §6.3)
            server = (chat_section(report, tools=session is not None and session.has("server")) if report is not None
                      else chat_section_without_report(progress["health"]["error"]))
        budget = budget_for(await self._catalog.context(run["model"]), tools=session is not None)
        if sources:
            documents = [f for m in remembered for f in m.get("files", ()) if f.kind != "image"]
            sources = fit_sources(sources, source_budget(user["text"], attachments, budget, history_documents=documents,
                                                         server=server))
        def build(files: bool = True) -> list[dict]:
            return build_messages(remembered, user["text"], attachments, sources, budget, tools=phone,
                                  history_files=files, server=server)

        messages = build()
        if sources:  # only what the model sees, and only once the prompt could be built
            self._publish_sources(run, sources)
        return messages, (lambda: build(False)) if any(m.get("files") for m in remembered) else None

    def _image_turns(self, history: list[dict]) -> list[dict]:
        """The user messages among the last IMAGE_TURNS answered turns of `history` that carry an image."""
        recent = [m for m in history[-2 * IMAGE_TURNS:] if m["role"] == "user"]
        return [m for m in recent if any((self._store.get_upload(i) or {}).get("kind") == "image"
                                         for i in m["attachments"])]

    def _remembered(self, history: list[dict], model: str) -> list[dict]:
        """History for build_messages: each user turn also carries the attachments it had (G1). Photos only from the
        last IMAGE_TURNS turns, newest first up to MAX_IMAGES, and only for a model that can see: the run's model was
        chosen at submit, and the history may have changed since."""
        photos = {m["id"] for m in self._image_turns(history)} if self._catalog.supports_vision(model) else set()
        room = MAX_IMAGES
        files = {}
        for message in reversed(history):
            if message["role"] != "user" or not message["attachments"]:
                continue
            files[message["id"]] = self._history_files(message["attachments"], message["id"] in photos, room)
            room -= sum(1 for f in files[message["id"]] if f.kind == "image")
        return [{**m, "files": files[m["id"]]} if m["id"] in files else m for m in history]

    def _history_files(self, upload_ids: list[str], photos: bool, room: int) -> list[Attachment]:
        """The attachments of one earlier turn. One whose row or file is gone is skipped, it never fails the run."""
        found = []
        for upload_id in upload_ids:
            upload = self._store.get_upload(upload_id)
            if upload is None:
                continue
            if upload["kind"] != "image":
                found.append(Attachment(kind=upload["kind"], name=upload["meta"].get("name", "dosya"),
                                        text=upload["text"]))
            elif photos and room > 0:
                try:
                    image = Path(upload["path"]).read_bytes()
                except OSError:
                    continue
                found.append(Attachment(kind="image", name=upload["meta"].get("name", "dosya"), image=image))
                room -= 1
        return found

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

    async def _generate(self, run: dict, messages: list[dict], progress: dict, watcher, session=None) -> dict:
        """Stream one model turn into progress["text"]. Returns the stream info (usage, finish_reason, reasoning) plus
        `text`, this turn's own text, `tool_calls`, the judged calls of a tool turn ([] otherwise), `final` (the turn
        was sent without tools, A1) and `dropped` (calls still came back on such a turn and were discarded).

        progress["text"] only ever holds text that was flushed, i.e. saved and published as run.delta. The text of
        a later turn is set off from the earlier text by a blank line.
        """
        limit = self._settings.busy_retry_limit
        start = len(progress["text"])
        payload = {"model": run["model"], "messages": messages}
        final = False
        if session is not None:
            final = session.last_turn()
            payload.update(session.payload())
            if final:
                payload["messages"] = with_final_rule(messages)
            session.turns += 1
        for attempt in range(limit + 1):
            info, buffer, turn_text = {}, "", ""
            separator = "\n\n" if progress["text"] else ""
            assembler = ToolCallAssembler() if session is not None else None
            extra = {"tool_calls": assembler} if assembler is not None else {}  # plain runs: the old call exactly
            if watcher is None:
                self._status(run, "generating", "")
            last_flush = time.monotonic()
            try:
                async for piece in self._upstream.chat_stream(
                        payload, info, on_open=lambda: self._stream_opened(run, progress, watcher), **extra):
                    if not turn_text:
                        buffer += separator
                    turn_text += piece
                    buffer += piece
                    now = time.monotonic()
                    if now - last_flush >= FLUSH_SECONDS:
                        pending, buffer = buffer, ""
                        self._flush(run, progress, pending)
                        last_flush = now
                if buffer:
                    pending, buffer = buffer, ""
                    self._flush(run, progress, pending)
                calls = assembler.calls(info.get("finish_reason")) if assembler is not None else []
                info.update(text=turn_text, final=final, dropped=final and bool(calls),
                            tool_calls=[] if final else calls)
                return info
            except BaseException as exc:  # includes CancelledError
                if buffer:
                    pending, buffer = buffer, ""
                    self._flush(run, progress, pending)  # the phone must see exactly the text that is saved
                if not isinstance(exc, UpstreamError):
                    raise
                if exc.code != "upstream_busy" or len(progress["text"]) > start or attempt == limit:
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

    async def _tool_turn(self, run: dict, session: ToolSession, info: dict, progress: dict) -> list[dict]:
        """Propose the calls of one turn in order (§11.6); returns the messages that continue the prompt."""
        replies = []
        for call in info["tool_calls"]:
            spec, problem = session.check(call)
            if problem is not None:
                LOG.info("run %s: tool call not proposed: %s", run["id"], problem)
                replies.append(tool_message(call, model_content(None, problem)))
                continue
            session.count(spec, call)
            outcome = (await self._ask_doctor(run, spec, call, progress) if spec.where == "server" else
                       await self._ask_phone(run, session, spec, call, reason_from(info["text"]), progress))
            if outcome.status == "ok":
                progress["tainted"] = progress["tainted"] or spec.untrusted
                progress["sensitive"] = progress["sensitive"] or spec.sensitive
            replies.append(tool_message(call, model_content(outcome)))
        return [assistant_echo(info["text"], info["tool_calls"]), *replies]

    async def _ask_doctor(self, run: dict, spec, call, progress: dict) -> Outcome:
        """One read-only look at this server. The raw result lives only in the prompt; the phone learns what was
        looked at, and only when it could be."""
        looked = describe(spec.name, call.arguments if isinstance(call.arguments, dict) else {})
        self._status(run, "reading", f"{READING[:-1]}: {looked}.")
        try:
            result = await doctor.ask({"op": "tool", "name": spec.name, "arguments": call.arguments},
                                      self._settings.doctor_socket)
        except doctor.DoctorUnavailable as exc:
            return Outcome("failed", {"error": str(exc)})
        result = bound_result(clean_result(result))
        if "error" in result:
            return Outcome("failed", result)
        shown = progress["health"]
        if looked not in shown["checks"]:
            self._publish_health(run, progress, {**shown, "checks": [*shown["checks"], looked]})
        return Outcome("ok", result)

    async def _ask_phone(self, run, session, spec, call, reason: str, progress: dict) -> Outcome:
        """One proposal, from the row to its outcome. Exactly one of REST, timeout, cancel or shutdown settles it."""
        forced = progress["tainted"]
        decision = session.decision(spec, forced)
        timeout = self._settings.tool_ask_seconds if decision == "ask" else self._settings.tool_auto_seconds
        proposal = self._propose(run, spec, call, reason, forced, decision, timeout)
        if proposal["status"] != "pending":
            return Outcome(proposal["status"])
        future = self._broker.register(proposal["id"])  # before any await: no answer can arrive unseen
        try:
            self._status(run, "waiting_tool", WAITING_DETAIL if decision == "ask" else RUNNING_DETAIL)
            try:
                return await asyncio.wait_for(asyncio.shield(future), timeout)
            except TimeoutError:
                if self._settle(proposal, "timeout"):
                    return Outcome("timeout")
                return future.result() if future.done() else Outcome("timeout")  # the phone won by a hair
        except BaseException as exc:
            # Cancel, shutdown, or a failure of the status publish or the settle: the row must never stay pending
            # for a run that is over. A no-op when the proposal was settled already.
            status = "unavailable" if self._closing or not isinstance(exc, asyncio.CancelledError) else "cancelled"
            try:
                self._settle(proposal, status)
            except Exception:
                LOG.exception("run %s: proposal %s could not be settled", run["id"], proposal["id"])
            raise
        finally:
            self._broker.discard(proposal["id"])

    def _propose(self, run, spec, call, reason, forced, decision, timeout) -> dict:
        """Store the proposal and tell the run's device, in one transaction (§11.5). A device without an open event
        socket cannot answer: the row is stored `unavailable` and only its tool.resolved is logged (T7)."""
        now = datetime.now(timezone.utc)
        proposal = {"id": new_id(), "run_id": run["id"], "conversation_id": run["conversation_id"],
                    "device_id": run["device_id"], "tool": spec.name, "tool_call_id": call.id,
                    "args": call.arguments, "risk": spec.risk, "reason": reason, "forced_ask": forced,
                    "decision": decision, "status": "pending", "created_at": iso(now),
                    "expires_at": iso(now + timedelta(seconds=timeout))}
        reachable = self._device_tools.is_connected(run["device_id"])
        with self._store.transaction():
            if self._store.get_conversation(run["conversation_id"]) is None:  # deleted meanwhile
                raise ApiError(404, "conversation_not_found", "Sohbet bulunamadı.")
            self._store.add_proposal(proposal)
            if reachable:
                event = self._store.append_event("tool.proposal", proposal_view(proposal, run["assistant_message_id"]),
                                                 device_id=run["device_id"])
            else:
                proposal["status"] = "unavailable"
                self._store.resolve_proposal(proposal["id"], status="unavailable", resolved_by="gateway",
                                             summary="unavailable")
                event = self._store.append_event("tool.resolved", {"proposal_id": proposal["id"],
                                                                   "run_id": run["id"], "status": "unavailable"},
                                                 device_id=run["device_id"])
        self._bus.deliver(event)
        return proposal

    def _settle(self, proposal: dict, status: str, by: str = "gateway", summary: str | None = None) -> bool:
        """Settle a pending proposal once (T8): the row and its tool.resolved in one transaction. False when it was
        settled already, or scrubbed together with its conversation."""
        with self._store.transaction():
            event = self._settle_row(proposal, status, by, summary)
        if event is None:
            return False
        self._bus.deliver(event)
        return True

    def _settle_row(self, proposal: dict, status: str, by: str = "gateway", summary: str | None = None) -> dict | None:
        """The transactional part of _settle: the logged tool.resolved, to be delivered once the caller's transaction
        has committed, or None when the proposal was not pending."""
        if not self._store.resolve_proposal(proposal["id"], status=status, resolved_by=by,
                                            summary=summary or status):
            return None
        return self._store.append_event("tool.resolved", {"proposal_id": proposal["id"], "run_id": proposal["run_id"],
                                                          "status": status}, device_id=proposal["device_id"])

    def accept_tool_result(self, proposal: dict, status: str, result) -> None:
        """POST /runs/{id}/tool-results (T9): the first answer wins and a repeat of it is accepted again.

        The event is delivered and the waiting run woken only after the transaction has committed."""
        spec = REGISTRY.get(proposal["tool"])
        value = bound_result(clean_result(result)) if result is not None else None
        summary = summarize(status, value, sensitive=bool(spec and spec.sensitive))
        with self._store.transaction():  # the deadline check and the compare-and-set are one step
            current = self._store.get_proposal(proposal["id"])
            expired = current is not None and current["status"] == "pending" and current["expires_at"] <= utcnow()
            if expired:
                event = self._settle_row(proposal, "timeout")  # the timer is late: settle it here, once
            else:
                event = self._settle_row(proposal, status, by="device", summary=summary)
        if event is not None:
            self._bus.deliver(event)
        if not expired and event is not None:
            self._broker.resolve(proposal["id"], Outcome(status, value))  # raw value: memory only (T11)
            return
        if expired:
            self._broker.resolve(proposal["id"], Outcome("timeout"))
        elif current is not None and current["resolved_by"] == "device":
            return
        raise ApiError(409, "proposal_expired", "Bu öneri artık geçerli değil.")
