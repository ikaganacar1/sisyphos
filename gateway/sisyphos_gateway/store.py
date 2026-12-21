"""SQLite persistence. One connection in autocommit mode; a lock serialises callers.

Rollback journal (not WAL): see the WAL note in Sisyphos-Deep-Research.md §8.
"""

import json
import sqlite3
import threading
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .ids import new_id

DEFAULT_TITLE = "Yeni sohbet"
TERMINAL_RUN_STATES = ("done", "error", "cancelled")

SCHEMA = """
CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    cert_sha256 TEXT NOT NULL UNIQUE,
    serial TEXT NOT NULL,
    created_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS devices_active_name ON devices (name) WHERE revoked_at IS NULL;
CREATE TABLE IF NOT EXISTS conversations (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    model TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    deleted_at TEXT
);
CREATE INDEX IF NOT EXISTS conversations_updated ON conversations (updated_at DESC, id DESC);
CREATE TABLE IF NOT EXISTS messages (
    seq INTEGER PRIMARY KEY,
    id TEXT NOT NULL UNIQUE,
    conversation_id TEXT NOT NULL REFERENCES conversations (id),
    role TEXT NOT NULL,
    text TEXT NOT NULL,
    model TEXT,
    status TEXT NOT NULL,
    sources TEXT NOT NULL DEFAULT '[]',
    attachments TEXT NOT NULL DEFAULT '[]',
    device_id TEXT,
    client_msg_id TEXT,
    request_hash TEXT,
    created_at TEXT NOT NULL,
    UNIQUE (device_id, client_msg_id)
);
CREATE INDEX IF NOT EXISTS messages_conversation ON messages (conversation_id);
CREATE TABLE IF NOT EXISTS runs (
    id TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL,
    user_message_id TEXT NOT NULL,
    assistant_message_id TEXT NOT NULL,
    model TEXT NOT NULL,
    web INTEGER NOT NULL,
    state TEXT NOT NULL,
    stage TEXT NOT NULL,
    error_code TEXT,
    error_message TEXT,
    usage TEXT,
    finish_reason TEXT,
    created_at TEXT NOT NULL,
    finished_at TEXT
);
CREATE INDEX IF NOT EXISTS runs_user_message ON runs (user_message_id);
CREATE TABLE IF NOT EXISTS uploads (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    mime TEXT NOT NULL,
    path TEXT NOT NULL,
    bytes INTEGER NOT NULL,
    text TEXT,
    meta TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS events (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    ts TEXT NOT NULL,
    type TEXT NOT NULL,
    data TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS alerts (
    id TEXT PRIMARY KEY,
    rule TEXT NOT NULL,
    subject TEXT NOT NULL,
    level TEXT NOT NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    opened_at TEXT NOT NULL,
    resolved_at TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS alerts_open ON alerts (rule, subject) WHERE resolved_at IS NULL;
"""


SCHEMA_VERSION = 1


def _add_missing_columns(conn: sqlite3.Connection, table: str, columns: dict[str, str]) -> None:
    present = {row["name"] for row in conn.execute(f"PRAGMA table_info({table})")}
    for column, definition in columns.items():
        if column not in present:
            conn.execute(f"ALTER TABLE {table} ADD COLUMN {column} {definition}")


def _migrate_to_1(conn: sqlite3.Connection) -> None:
    """Pre-release databases lack messages.request_hash and runs.finish_reason."""
    _add_missing_columns(conn, "messages", {"request_hash": "TEXT"})
    _add_missing_columns(conn, "runs", {"finish_reason": "TEXT"})


MIGRATIONS = [(1, _migrate_to_1)]  # (target version, step), in ascending order


def iso(moment: datetime) -> str:
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def utcnow() -> str:
    return iso(datetime.now(timezone.utc))


class Store:
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self._conn = sqlite3.connect(path, check_same_thread=False, isolation_level=None, timeout=5)
        self._conn.row_factory = sqlite3.Row
        self._lock = threading.RLock()  # re-entrant: store methods run inside transaction()
        self._depth = 0
        with self._lock:
            self._conn.execute("PRAGMA foreign_keys = ON")
            self._migrate()

    def _migrate(self) -> None:
        """Create or upgrade the schema in one transaction, tracked by PRAGMA user_version."""
        current = self._conn.execute("PRAGMA user_version").fetchone()[0]
        if current > SCHEMA_VERSION:
            raise RuntimeError(f"The gateway is older than its database (schema {current}, "
                               f"this gateway understands {SCHEMA_VERSION}). Upgrade the gateway.")
        self._conn.execute("BEGIN IMMEDIATE")
        try:
            # executescript would commit implicitly, so run the statements one by one inside the transaction.
            for statement in SCHEMA.split(";\n"):
                if statement.strip():
                    self._conn.execute(statement)
            for target, step in MIGRATIONS:
                if current < target:
                    step(self._conn)
            self._conn.execute(f"PRAGMA user_version = {SCHEMA_VERSION}")
            self._conn.execute("COMMIT")
        except BaseException:
            if self._conn.in_transaction:
                self._conn.execute("ROLLBACK")
            raise

    def close(self) -> None:
        self._conn.close()

    @contextmanager
    def transaction(self):
        """Group several store calls into one atomic write. Keep the body synchronous (no await)."""
        with self._lock:
            if self._depth:  # nested: join the outer transaction, which commits or rolls back
                yield
                return
            self._conn.execute("BEGIN IMMEDIATE")
            self._depth = 1
            try:
                yield
                self._conn.execute("COMMIT")
            except BaseException:
                if self._conn.in_transaction:
                    self._conn.execute("ROLLBACK")
                raise
            finally:
                self._depth = 0

    def _one(self, sql, params=()):
        with self._lock:
            row = self._conn.execute(sql, params).fetchone()
        return dict(row) if row is not None else None

    def _all(self, sql, params=()):
        with self._lock:
            return [dict(row) for row in self._conn.execute(sql, params).fetchall()]

    def _exec(self, sql, params=()):
        with self._lock:
            return self._conn.execute(sql, params)

    # Devices

    def add_device(self, name: str, cert_sha256: str, serial: str) -> dict:
        device = {"id": new_id(), "name": name, "cert_sha256": cert_sha256, "serial": serial,
                  "created_at": utcnow(), "last_seen_at": None, "revoked_at": None}
        self._exec(
            "INSERT INTO devices (id, name, cert_sha256, serial, created_at, last_seen_at, revoked_at) "
            "VALUES (:id, :name, :cert_sha256, :serial, :created_at, :last_seen_at, :revoked_at)",
            device,
        )
        return device

    def device_by_fingerprint(self, cert_sha256: str) -> dict | None:
        return self._one("SELECT * FROM devices WHERE cert_sha256 = ?", (cert_sha256,))

    def revoke_device(self, name: str) -> bool:
        cursor = self._exec("UPDATE devices SET revoked_at = ? WHERE name = ? AND revoked_at IS NULL",
                            (utcnow(), name))
        return cursor.rowcount == 1

    def list_devices(self) -> list[dict]:
        return self._all("SELECT * FROM devices ORDER BY created_at")

    def touch_device(self, device_id: str) -> None:
        self._exec("UPDATE devices SET last_seen_at = ? WHERE id = ?", (utcnow(), device_id))

    # Conversations

    def create_conversation(self, title: str | None = None, model: str | None = None) -> dict:
        now = utcnow()
        conversation = {"id": new_id(), "title": title or DEFAULT_TITLE, "model": model,
                        "created_at": now, "updated_at": now, "deleted_at": None}
        self._exec(
            "INSERT INTO conversations (id, title, model, created_at, updated_at, deleted_at) "
            "VALUES (:id, :title, :model, :created_at, :updated_at, :deleted_at)",
            conversation,
        )
        return conversation

    def get_conversation(self, conversation_id: str) -> dict | None:
        return self._one("SELECT * FROM conversations WHERE id = ? AND deleted_at IS NULL", (conversation_id,))

    def list_conversations(self, cursor: str | None = None, limit: int = 30) -> tuple[list[dict], str | None]:
        if cursor:
            updated_at, separator, last_id = cursor.partition("|")
            if not separator or not updated_at or not last_id:
                raise ValueError("invalid cursor")
            rows = self._all(
                "SELECT * FROM conversations WHERE deleted_at IS NULL "
                "AND (updated_at < ? OR (updated_at = ? AND id < ?)) "
                "ORDER BY updated_at DESC, id DESC LIMIT ?",
                (updated_at, updated_at, last_id, limit + 1),
            )
        else:
            rows = self._all(
                "SELECT * FROM conversations WHERE deleted_at IS NULL ORDER BY updated_at DESC, id DESC LIMIT ?",
                (limit + 1,),
            )
        if len(rows) <= limit:
            return rows, None
        rows = rows[:limit]
        return rows, f"{rows[-1]['updated_at']}|{rows[-1]['id']}"

    def update_conversation(self, conversation_id: str, *, title: str | None = None,
                            model: str | None = None) -> dict | None:
        fields, params = ["updated_at = ?"], [utcnow()]
        if title is not None:
            fields.append("title = ?")
            params.append(title)
        if model is not None:
            fields.append("model = ?")
            params.append(model)
        params.append(conversation_id)
        self._exec(f"UPDATE conversations SET {', '.join(fields)} WHERE id = ? AND deleted_at IS NULL", params)
        return self.get_conversation(conversation_id)

    def delete_conversation(self, conversation_id: str) -> bool:
        cursor = self._exec("UPDATE conversations SET deleted_at = ? WHERE id = ? AND deleted_at IS NULL",
                            (utcnow(), conversation_id))
        return cursor.rowcount == 1

    # Messages

    @staticmethod
    def _message(row: dict | None) -> dict | None:
        if row is None:
            return None
        row.pop("seq", None)
        row["sources"] = json.loads(row["sources"])
        row["attachments"] = json.loads(row["attachments"])
        return row

    def add_message(self, conversation_id: str, role: str, text: str, *, model: str | None = None,
                    status: str = "done", attachments=(), device_id: str | None = None,
                    client_msg_id: str | None = None, request_hash: str | None = None) -> dict:
        message = {"id": new_id(), "conversation_id": conversation_id, "role": role, "text": text,
                   "model": model, "status": status, "sources": [], "attachments": list(attachments),
                   "device_id": device_id, "client_msg_id": client_msg_id, "request_hash": request_hash,
                   "created_at": utcnow()}
        self._exec(
            "INSERT INTO messages (id, conversation_id, role, text, model, status, sources, attachments, "
            "device_id, client_msg_id, request_hash, created_at) VALUES (?, ?, ?, ?, ?, ?, '[]', ?, ?, ?, ?, ?)",
            (message["id"], conversation_id, role, text, model, status, json.dumps(message["attachments"]),
             device_id, client_msg_id, request_hash, message["created_at"]),
        )
        return message

    def get_message(self, message_id: str) -> dict | None:
        return self._message(self._one("SELECT * FROM messages WHERE id = ?", (message_id,)))

    def find_message_by_client_id(self, device_id: str, client_msg_id: str) -> dict | None:
        return self._message(self._one("SELECT * FROM messages WHERE device_id = ? AND client_msg_id = ?",
                                       (device_id, client_msg_id)))

    def list_messages(self, conversation_id: str, before: str | None = None, limit: int = 50) -> list[dict]:
        query, params = "SELECT * FROM messages WHERE conversation_id = ?", [conversation_id]
        if before:
            query += " AND rowid < (SELECT rowid FROM messages WHERE id = ? AND conversation_id = ?)"
            params.extend([before, conversation_id])
        query += " ORDER BY rowid DESC LIMIT ?"
        params.append(limit)
        return [self._message(row) for row in reversed(self._all(query, params))]

    def update_message(self, message_id: str, *, text: str | None = None, status: str | None = None,
                       sources: list | None = None) -> None:
        fields, params = [], []
        if text is not None:
            fields.append("text = ?")
            params.append(text)
        if status is not None:
            fields.append("status = ?")
            params.append(status)
        if sources is not None:
            fields.append("sources = ?")
            params.append(json.dumps(sources, ensure_ascii=False))
        if fields:
            params.append(message_id)
            self._exec(f"UPDATE messages SET {', '.join(fields)} WHERE id = ?", params)

    # Runs

    @staticmethod
    def _run(row: dict | None) -> dict | None:
        if row is None:
            return None
        row["web"] = bool(row["web"])
        row["usage"] = json.loads(row["usage"]) if row["usage"] else None
        return row

    def create_run(self, *, conversation_id: str, user_message_id: str, assistant_message_id: str,
                   model: str, web: bool) -> dict:
        run = {"id": new_id(), "conversation_id": conversation_id, "user_message_id": user_message_id,
               "assistant_message_id": assistant_message_id, "model": model, "web": bool(web),
               "state": "queued", "stage": "queued", "error_code": None, "error_message": None,
               "usage": None, "finish_reason": None, "created_at": utcnow(), "finished_at": None}
        self._exec(
            "INSERT INTO runs (id, conversation_id, user_message_id, assistant_message_id, model, web, state, "
            "stage, created_at) VALUES (?, ?, ?, ?, ?, ?, 'queued', 'queued', ?)",
            (run["id"], conversation_id, user_message_id, assistant_message_id, model, int(bool(web)),
             run["created_at"]),
        )
        return run

    def get_run(self, run_id: str) -> dict | None:
        return self._run(self._one("SELECT * FROM runs WHERE id = ?", (run_id,)))

    def run_for_user_message(self, message_id: str) -> dict | None:
        return self._run(self._one("SELECT * FROM runs WHERE user_message_id = ?", (message_id,)))

    def runs_for_messages(self, message_ids: list[str]) -> dict[str, dict]:
        """Runs that started or write any of the given messages, keyed by message id. One query."""
        if not message_ids:
            return {}
        marks = ", ".join("?" for _ in message_ids)
        rows = self._all(f"SELECT * FROM runs WHERE user_message_id IN ({marks}) OR assistant_message_id IN ({marks})",
                         [*message_ids, *message_ids])
        found = {}
        for row in rows:
            run = self._run(row)
            found[run["user_message_id"]] = run
            found[run["assistant_message_id"]] = run
        return {message_id: found[message_id] for message_id in message_ids if message_id in found}

    def update_run(self, run_id: str, *, state: str | None = None, stage: str | None = None,
                   error_code: str | None = None, error_message: str | None = None,
                   usage: dict | None = None, finish_reason: str | None = None,
                   finished: bool = False) -> None:
        fields, params = [], []
        for column, value in (("state", state), ("stage", stage), ("error_code", error_code),
                              ("error_message", error_message), ("finish_reason", finish_reason)):
            if value is not None:
                fields.append(f"{column} = ?")
                params.append(value)
        if usage is not None:
            fields.append("usage = ?")
            params.append(json.dumps(usage))
        if finished:
            fields.append("finished_at = ?")
            params.append(utcnow())
        if fields:
            params.append(run_id)
            self._exec(f"UPDATE runs SET {', '.join(fields)} WHERE id = ?", params)

    def interrupted_runs(self) -> list[dict]:
        placeholders = ", ".join("?" for _ in TERMINAL_RUN_STATES)
        rows = self._all(f"SELECT * FROM runs WHERE state NOT IN ({placeholders})", TERMINAL_RUN_STATES)
        return [self._run(row) for row in rows]

    # Uploads

    def add_upload(self, *, upload_id: str, device_id: str, kind: str, mime: str, path: str, size: int,
                   text: str | None, meta: dict) -> dict:
        created_at = utcnow()
        self._exec(
            "INSERT INTO uploads (id, device_id, kind, mime, path, bytes, text, meta, created_at) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (upload_id, device_id, kind, mime, path, size, text, json.dumps(meta, ensure_ascii=False), created_at),
        )
        return {"id": upload_id, "device_id": device_id, "kind": kind, "mime": mime, "path": path,
                "bytes": size, "text": text, "meta": meta, "created_at": created_at}

    def get_upload(self, upload_id: str) -> dict | None:
        row = self._one("SELECT * FROM uploads WHERE id = ?", (upload_id,))
        if row is not None:
            row["meta"] = json.loads(row["meta"])
        return row

    def stale_uploads(self, created_before: str) -> list[dict]:
        """Uploads older than the cutoff that no live conversation's message refers to."""
        return self._all(
            "SELECT u.* FROM uploads u WHERE u.created_at < ? AND NOT EXISTS ("
            " SELECT 1 FROM messages m JOIN conversations c ON c.id = m.conversation_id,"
            " json_each(m.attachments) a WHERE a.value = u.id AND c.deleted_at IS NULL)",
            (created_before,),
        )

    def delete_upload(self, upload_id: str) -> None:
        self._exec("DELETE FROM uploads WHERE id = ?", (upload_id,))

    # Events

    def append_event(self, type_: str, data: dict) -> dict:
        ts = utcnow()
        cursor = self._exec("INSERT INTO events (ts, type, data) VALUES (?, ?, ?)",
                            (ts, type_, json.dumps(data, ensure_ascii=False)))
        return {"seq": cursor.lastrowid, "ts": ts, "type": type_, "data": data}

    def events_after(self, seq: int, limit: int = 1000) -> list[dict]:
        rows = self._all("SELECT * FROM events WHERE seq > ? ORDER BY seq LIMIT ?", (seq, limit))
        return [{"seq": r["seq"], "ts": r["ts"], "type": r["type"], "data": json.loads(r["data"])} for r in rows]

    def event_bounds(self) -> tuple[int, int]:
        """(lowest seq still stored, last seq ever assigned). Empty log → (high + 1, high)."""
        with self._lock:
            sequence = self._one("SELECT seq FROM sqlite_sequence WHERE name = 'events'")
            high = sequence["seq"] if sequence else 0
            low = self._one("SELECT MIN(seq) AS low FROM events")["low"]
        return (low if low is not None else high + 1), high

    def prune_events(self, max_rows: int, max_days: int) -> None:
        cutoff = iso(datetime.now(timezone.utc) - timedelta(days=max_days))
        self._exec("DELETE FROM events WHERE ts < ?", (cutoff,))
        self._exec("DELETE FROM events WHERE seq <= (SELECT MAX(seq) FROM events) - ?", (max_rows,))

    # Alerts

    def open_alert(self, rule: str, subject: str, level: str, title: str, body: str) -> dict | None:
        with self.transaction():
            if self._one("SELECT id FROM alerts WHERE rule = ? AND subject = ? AND resolved_at IS NULL",
                         (rule, subject)):
                return None
            alert = {"id": new_id(), "rule": rule, "subject": subject, "level": level, "title": title,
                     "body": body, "opened_at": utcnow(), "resolved_at": None}
            self._exec(
                "INSERT INTO alerts (id, rule, subject, level, title, body, opened_at, resolved_at) "
                "VALUES (:id, :rule, :subject, :level, :title, :body, :opened_at, :resolved_at)",
                alert,
            )
            return alert

    def resolve_alert(self, rule: str, subject: str) -> dict | None:
        with self.transaction():
            alert = self._one("SELECT * FROM alerts WHERE rule = ? AND subject = ? AND resolved_at IS NULL",
                              (rule, subject))
            if alert is None:
                return None
            alert["resolved_at"] = utcnow()
            self._exec("UPDATE alerts SET resolved_at = ? WHERE id = ?", (alert["resolved_at"], alert["id"]))
            return alert

    def open_alerts(self) -> list[dict]:
        return self._all("SELECT * FROM alerts WHERE resolved_at IS NULL ORDER BY opened_at")
