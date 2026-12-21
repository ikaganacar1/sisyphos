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
    name TEXT NOT NULL UNIQUE,
    cert_sha256 TEXT NOT NULL UNIQUE,
    serial TEXT NOT NULL,
    created_at TEXT NOT NULL,
    last_seen_at TEXT,
    revoked_at TEXT
);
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
    id TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL REFERENCES conversations (id),
    role TEXT NOT NULL,
    text TEXT NOT NULL,
    model TEXT,
    status TEXT NOT NULL,
    sources TEXT NOT NULL DEFAULT '[]',
    attachments TEXT NOT NULL DEFAULT '[]',
    device_id TEXT,
    client_msg_id TEXT,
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
"""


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
        with self._lock:
            self._conn.execute("PRAGMA foreign_keys = ON")
            self._conn.executescript(SCHEMA)

    def close(self) -> None:
        self._conn.close()

    @contextmanager
    def transaction(self):
        """Group several store calls into one atomic write. Keep the body synchronous (no await)."""
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                yield
            except BaseException:
                self._conn.execute("ROLLBACK")
                raise
            self._conn.execute("COMMIT")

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
            updated_at, _, last_id = cursor.partition("|")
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
        row["sources"] = json.loads(row["sources"])
        row["attachments"] = json.loads(row["attachments"])
        return row

    def add_message(self, conversation_id: str, role: str, text: str, *, model: str | None = None,
                    status: str = "done", attachments=(), device_id: str | None = None,
                    client_msg_id: str | None = None) -> dict:
        message = {"id": new_id(), "conversation_id": conversation_id, "role": role, "text": text,
                   "model": model, "status": status, "sources": [], "attachments": list(attachments),
                   "device_id": device_id, "client_msg_id": client_msg_id, "created_at": utcnow()}
        self._exec(
            "INSERT INTO messages (id, conversation_id, role, text, model, status, sources, attachments, "
            "device_id, client_msg_id, created_at) VALUES (?, ?, ?, ?, ?, ?, '[]', ?, ?, ?, ?)",
            (message["id"], conversation_id, role, text, model, status, json.dumps(message["attachments"]),
             device_id, client_msg_id, message["created_at"]),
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
            query += " AND rowid < (SELECT rowid FROM messages WHERE id = ?)"
            params.append(before)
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
