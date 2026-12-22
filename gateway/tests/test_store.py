import sqlite3
import time

import pytest

from sisyphos_gateway.store import ALL_DEVICES, DEFAULT_TITLE, SCHEMA_VERSION, Store


def test_device_lookup_and_revoke(store):
    store.add_device("pixel", "ab" * 32, "01")
    assert store.device_by_fingerprint("ab" * 32)["name"] == "pixel"
    assert store.revoke_device("pixel") is True
    assert store.device_by_fingerprint("ab" * 32)["revoked_at"] is not None
    assert store.revoke_device("pixel") is False


def test_transaction_commits_or_rolls_back(store):
    with store.transaction():
        store.create_conversation(title="kalır")
    with pytest.raises(RuntimeError):
        with store.transaction():
            store.create_conversation(title="gider")
            raise RuntimeError
    assert [c["title"] for c in store.list_conversations()[0]] == ["kalır"]


def test_new_conversation_has_default_title(store):
    assert store.create_conversation()["title"] == DEFAULT_TITLE


def test_conversation_pagination_newest_first(store):
    created = [store.create_conversation(title=f"c{i}") for i in range(5)]
    for conversation in created:
        time.sleep(0.002)
        store.update_conversation(conversation["id"])
    page1, cursor1 = store.list_conversations(limit=2)
    page2, cursor2 = store.list_conversations(cursor1, limit=2)
    page3, cursor3 = store.list_conversations(cursor2, limit=2)
    assert [c["title"] for c in page1 + page2 + page3] == ["c4", "c3", "c2", "c1", "c0"]
    assert cursor3 is None


def test_deleted_conversation_is_hidden(store):
    conversation = store.create_conversation()
    assert store.delete_conversation(conversation["id"]) is True
    assert store.get_conversation(conversation["id"]) is None
    assert store.list_conversations()[0] == []


def test_messages_keep_insertion_order_and_client_id_is_unique(store):
    conversation = store.create_conversation()
    first = store.add_message(conversation["id"], "user", "a", device_id="d1", client_msg_id="m-0001")
    second = store.add_message(conversation["id"], "assistant", "", status="pending")
    assert [m["id"] for m in store.list_messages(conversation["id"])] == [first["id"], second["id"]]
    assert store.find_message_by_client_id("d1", "m-0001")["id"] == first["id"]
    with pytest.raises(sqlite3.IntegrityError):
        store.add_message(conversation["id"], "user", "again", device_id="d1", client_msg_id="m-0001")


def test_message_paging_before(store):
    conversation = store.create_conversation()
    ids = [store.add_message(conversation["id"], "user", str(i))["id"] for i in range(5)]
    assert [m["text"] for m in store.list_messages(conversation["id"], limit=2)] == ["3", "4"]
    assert [m["text"] for m in store.list_messages(conversation["id"], before=ids[3], limit=2)] == ["1", "2"]


def test_update_message_sources_round_trip(store):
    conversation = store.create_conversation()
    message = store.add_message(conversation["id"], "assistant", "", status="pending")
    store.update_message(message["id"], text="cevap", status="done", sources=[{"n": 1, "url": "https://a.example"}])
    saved = store.get_message(message["id"])
    assert (saved["text"], saved["status"], saved["sources"][0]["n"]) == ("cevap", "done", 1)


def _run(store):
    conversation = store.create_conversation()
    user = store.add_message(conversation["id"], "user", "soru")
    assistant = store.add_message(conversation["id"], "assistant", "", status="pending")
    return store.create_run(conversation_id=conversation["id"], user_message_id=user["id"],
                            assistant_message_id=assistant["id"], model="muse-fast", web=True)


def test_runs_and_interrupted_runs(store):
    run = _run(store)
    assert store.get_run(run["id"])["web"] is True
    assert store.run_for_user_message(run["user_message_id"])["id"] == run["id"]
    assert [r["id"] for r in store.interrupted_runs()] == [run["id"]]
    store.update_run(run["id"], state="done", stage="done", usage={"completion_tokens": 3}, finished=True)
    saved = store.get_run(run["id"])
    assert saved["usage"] == {"completion_tokens": 3} and saved["finished_at"] is not None
    assert store.interrupted_runs() == []


def test_upload_round_trip(store):
    store.add_upload(upload_id="U1", device_id="d1", kind="pdf", mime="application/pdf",
                     path="/tmp/U1.pdf", size=10, text="metin", meta={"pages": 2})
    assert store.get_upload("U1")["meta"] == {"pages": 2}
    assert store.get_upload("missing") is None


def test_events_sequence_bounds_and_prune(store):
    assert store.event_bounds() == (1, 0)
    seqs = [store.append_event("t", {"i": i})["seq"] for i in range(5)]
    assert seqs == sorted(seqs)
    assert [e["data"]["i"] for e in store.events_after(seqs[1], device_id=ALL_DEVICES)] == [2, 3, 4]
    store.prune_events(max_rows=2, max_days=7)
    assert store.event_bounds() == (seqs[3], seqs[4])
    assert store.append_event("t", {})["seq"] == seqs[4] + 1


def test_stale_uploads_are_unreferenced_or_from_deleted_conversations(store):
    for upload_id in ("KEPT", "ORPHAN", "DELETED"):
        store.add_upload(upload_id=upload_id, device_id="d1", kind="text", mime="text/plain",
                         path=f"/tmp/{upload_id}.txt", size=1, text="x", meta={})
    live = store.create_conversation()
    gone = store.create_conversation()
    store.add_message(live["id"], "user", "a", attachments=["KEPT"])
    store.add_message(gone["id"], "user", "b", attachments=["DELETED"])
    store.delete_conversation(gone["id"])
    assert store.stale_uploads("0000") == []
    stale = store.stale_uploads("9999")
    assert sorted(u["id"] for u in stale) == ["DELETED", "ORPHAN"]
    store.delete_upload("ORPHAN")
    assert store.get_upload("ORPHAN") is None


def test_alert_open_is_deduplicated(store):
    assert store.open_alert("gpu_hot", "gpu0", "warning", "Sıcak", "90 °C") is not None
    assert store.open_alert("gpu_hot", "gpu0", "warning", "Sıcak", "90 °C") is None
    assert [a["subject"] for a in store.open_alerts()] == ["gpu0"]
    assert store.resolve_alert("gpu_hot", "gpu0")["resolved_at"] is not None
    assert store.resolve_alert("gpu_hot", "gpu0") is None
    assert store.open_alerts() == []


def test_revoked_device_name_can_be_reused(store):
    store.add_device("pixel", "aa" * 32, "01")
    store.revoke_device("pixel")
    again = store.add_device("pixel", "bb" * 32, "02")
    assert again["name"] == "pixel"
    with pytest.raises(sqlite3.IntegrityError):
        store.add_device("pixel", "cc" * 32, "03")


def test_conversation_pagination_with_tied_timestamps(store):
    ids = {store.create_conversation(title=f"c{i}")["id"] for i in range(3)}
    store._exec("UPDATE conversations SET updated_at = '2026-01-01T00:00:00.000Z'")
    seen, cursor = [], None
    for _ in range(10):
        page, cursor = store.list_conversations(cursor, limit=1)
        seen += [c["id"] for c in page]
        if cursor is None:
            break
    assert cursor is None
    assert sorted(seen) == sorted(ids)


@pytest.mark.parametrize("cursor", ["no-separator", "2026-01-01T00:00:00.000Z|", "|abc"])
def test_malformed_conversation_cursor_is_rejected(store, cursor):
    with pytest.raises(ValueError):
        store.list_conversations(cursor)


def test_before_must_belong_to_the_conversation(store):
    first = store.create_conversation()
    other = store.create_conversation()
    foreign = store.add_message(other["id"], "user", "x")
    store.add_message(first["id"], "user", "y")
    assert store.list_messages(first["id"], before="missing") == []
    assert store.list_messages(first["id"], before=foreign["id"]) == []


def test_message_dicts_do_not_expose_seq(store):
    conversation = store.create_conversation()
    message = store.add_message(conversation["id"], "user", "a")
    assert "seq" not in store.get_message(message["id"])
    assert "seq" not in store.list_messages(conversation["id"])[0]


def test_rolled_back_event_leaves_no_trace(store):
    with pytest.raises(RuntimeError):
        with store.transaction():
            store.append_event("t", {})
            raise RuntimeError
    assert store.event_bounds() == (1, 0)
    assert store.append_event("t", {})["seq"] == 1


def test_failing_commit_does_not_wedge_the_connection(store):
    store._exec("PRAGMA foreign_keys = ON")
    with pytest.raises(sqlite3.IntegrityError):
        with store.transaction():
            store._exec("PRAGMA defer_foreign_keys = ON")
            store.add_message("no-such-conversation", "user", "x")
    with store.transaction():
        store.create_conversation(title="ok")
    assert [c["title"] for c in store.list_conversations()[0]] == ["ok"]


def test_database_refuses_second_open_alert(store):
    store.open_alert("r", "s", "warning", "t", "b")
    with pytest.raises(sqlite3.IntegrityError):
        store._exec("INSERT INTO alerts (id, rule, subject, level, title, body, opened_at) "
                    "VALUES ('x', 'r', 's', 'warning', 't', 'b', 'now')")
    with store.transaction():
        assert store.open_alert("r", "s", "warning", "t", "b") is None
    assert len(store.open_alerts()) == 1


def test_request_hash_and_finish_reason_round_trip(store):
    conversation = store.create_conversation()
    message = store.add_message(conversation["id"], "user", "a", device_id="d1", client_msg_id="m-0001",
                                request_hash="abc")
    assert store.get_message(message["id"])["request_hash"] == "abc"
    assistant = store.add_message(conversation["id"], "assistant", "", status="pending")
    run = store.create_run(conversation_id=conversation["id"], user_message_id=message["id"],
                           assistant_message_id=assistant["id"], model="m", web=False)
    assert store.get_run(run["id"])["finish_reason"] is None
    store.update_run(run["id"], finish_reason="length")
    assert store.get_run(run["id"])["finish_reason"] == "length"


OLD_SCHEMA = """
CREATE TABLE conversations (id TEXT PRIMARY KEY, title TEXT NOT NULL, model TEXT, created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL, deleted_at TEXT);
CREATE TABLE messages (seq INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, conversation_id TEXT NOT NULL,
    role TEXT NOT NULL, text TEXT NOT NULL, model TEXT, status TEXT NOT NULL, sources TEXT NOT NULL DEFAULT '[]',
    attachments TEXT NOT NULL DEFAULT '[]', device_id TEXT, client_msg_id TEXT, created_at TEXT NOT NULL,
    UNIQUE (device_id, client_msg_id));
CREATE TABLE runs (id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, user_message_id TEXT NOT NULL,
    assistant_message_id TEXT NOT NULL, model TEXT NOT NULL, web INTEGER NOT NULL, state TEXT NOT NULL,
    stage TEXT NOT NULL, error_code TEXT, error_message TEXT, usage TEXT, created_at TEXT NOT NULL,
    finished_at TEXT);
"""


def old_database(path):
    conn = sqlite3.connect(path)
    conn.executescript(OLD_SCHEMA)
    conn.close()


def columns(path, table):
    conn = sqlite3.connect(path)
    try:
        return {row[1] for row in conn.execute(f"PRAGMA table_info({table})")}
    finally:
        conn.close()


def user_version(path):
    conn = sqlite3.connect(path)
    try:
        return conn.execute("PRAGMA user_version").fetchone()[0]
    finally:
        conn.close()


def test_fresh_database_gets_the_current_version(tmp_path):
    Store(tmp_path / "db.sqlite").close()
    assert user_version(tmp_path / "db.sqlite") == SCHEMA_VERSION == 3


def test_old_database_is_migrated(tmp_path):
    path = tmp_path / "db.sqlite"
    old_database(path)
    store = Store(path)
    assert "request_hash" in columns(path, "messages") and "finish_reason" in columns(path, "runs")
    assert {"tainted", "sensitive_origin"} <= columns(path, "messages")
    assert {"tools", "device_id"} <= columns(path, "runs") and "device_id" in columns(path, "events")
    assert user_version(path) == 3
    conversation = store.create_conversation()
    message = store.add_message(conversation["id"], "user", "x", request_hash="h")
    run = store.create_run(conversation_id=conversation["id"], user_message_id=message["id"],
                           assistant_message_id="a", model="m", web=False)
    store.update_run(run["id"], finish_reason="stop")
    assert store.get_run(run["id"])["finish_reason"] == "stop"
    store.close()


def test_migration_is_idempotent(tmp_path):
    path = tmp_path / "db.sqlite"
    old_database(path)
    Store(path).close()
    Store(path).close()
    assert user_version(path) == 3


def test_database_newer_than_the_gateway_is_refused(tmp_path):
    path = tmp_path / "db.sqlite"
    Store(path).close()
    conn = sqlite3.connect(path)
    conn.execute("PRAGMA user_version = 99")
    conn.close()
    with pytest.raises(RuntimeError, match="older than its database"):
        Store(path)


V1_SCHEMA = """
CREATE TABLE conversations (id TEXT PRIMARY KEY, title TEXT NOT NULL, model TEXT, created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL, deleted_at TEXT);
CREATE TABLE messages (seq INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, conversation_id TEXT NOT NULL,
    role TEXT NOT NULL, text TEXT NOT NULL, model TEXT, status TEXT NOT NULL, sources TEXT NOT NULL DEFAULT '[]',
    attachments TEXT NOT NULL DEFAULT '[]', device_id TEXT, client_msg_id TEXT, request_hash TEXT,
    created_at TEXT NOT NULL, UNIQUE (device_id, client_msg_id));
CREATE TABLE runs (id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, user_message_id TEXT NOT NULL,
    assistant_message_id TEXT NOT NULL, model TEXT NOT NULL, web INTEGER NOT NULL, state TEXT NOT NULL,
    stage TEXT NOT NULL, error_code TEXT, error_message TEXT, usage TEXT, finish_reason TEXT,
    created_at TEXT NOT NULL, finished_at TEXT);
CREATE TABLE events (seq INTEGER PRIMARY KEY AUTOINCREMENT, ts TEXT NOT NULL, type TEXT NOT NULL, data TEXT NOT NULL);
INSERT INTO conversations VALUES ('c1', 'Yeni sohbet', NULL, '2026-12-01T00:00:00.000Z', '2026-12-01T00:00:00.000Z',
    NULL);
INSERT INTO messages (id, conversation_id, role, text, status, created_at)
    VALUES ('m1', 'c1', 'user', 'eski', 'done', '2026-12-01T00:00:00.000Z');
INSERT INTO events (ts, type, data) VALUES ('2026-12-01T00:00:00.000Z', 'old', '{}');
PRAGMA user_version = 1;
"""


def test_version_1_database_gains_the_p4a_columns(tmp_path):
    path = tmp_path / "db.sqlite"
    conn = sqlite3.connect(path)
    conn.executescript(V1_SCHEMA)
    conn.close()
    store = Store(path)
    assert user_version(path) == 3
    message = store.get_message("m1")
    assert message["tainted"] is False and message["sensitive_origin"] is False
    assert store.events_after(0, device_id=ALL_DEVICES) == [{"seq": 1, "ts": "2026-12-01T00:00:00.000Z", "type": "old", "data": {}}]
    assert store.pending_proposals("r1") == []
    store.close()


def test_version_1_migration_backfills_taint_from_attachments_sources_and_web_runs(tmp_path):
    path = tmp_path / "db.sqlite"
    conn = sqlite3.connect(path)
    conn.executescript(V1_SCHEMA)
    now = "'2026-12-01T00:00:00.000Z'"
    for message_id, role, attachments, sources in (
            ("u-att", "user", '["up1"]', "[]"), ("a-src", "assistant", "[]", '[{"n": 1}]'),
            ("a-web", "assistant", "[]", "[]"), ("a-plain", "assistant", "[]", "[]"),
            ("u-plain", "user", "[]", "[]")):
        conn.execute("INSERT INTO messages (id, conversation_id, role, text, status, attachments, sources, "
                     "created_at) VALUES (?, 'c1', ?, 'x', 'done', ?, ?, " + now + ")",
                     (message_id, role, attachments, sources))
    for run_id, assistant_id, web in (("r1", "a-web", 1), ("r2", "a-plain", 0)):
        conn.execute("INSERT INTO runs (id, conversation_id, user_message_id, assistant_message_id, model, web, "
                     "state, stage, created_at) VALUES (?, 'c1', 'u-plain', ?, 'm', ?, 'done', 'done', " + now + ")",
                     (run_id, assistant_id, web))
    conn.commit()
    conn.close()
    store = Store(path)
    tainted = {m: store.get_message(m)["tainted"] for m in ("m1", "u-att", "a-src", "a-web", "a-plain", "u-plain")}
    assert tainted == {"m1": False, "u-att": True, "a-src": True, "a-web": True, "a-plain": False,
                       "u-plain": False}
    store.close()


def test_message_taint_flags_round_trip(store):
    conversation = store.create_conversation()
    message = store.add_message(conversation["id"], "user", "x", tainted=True)
    assert store.get_message(message["id"])["tainted"] is True
    store.update_message(message["id"], sensitive_origin=True)
    stored = store.get_message(message["id"])
    assert stored["tainted"] is True and stored["sensitive_origin"] is True


def test_run_tools_and_device_round_trip(store):
    conversation = store.create_conversation()
    run = store.create_run(conversation_id=conversation["id"], user_message_id="u", assistant_message_id="a",
                           model="m", web=False, tools=True, device_id="d1")
    stored = store.get_run(run["id"])
    assert stored["tools"] is True and stored["device_id"] == "d1"


def test_scoped_events_are_filtered_per_device(store):
    store.append_event("all", {})
    scoped = store.append_event("mine", {"n": 1}, device_id="A")
    store.append_event("theirs", {}, device_id="B")
    assert scoped["device_id"] == "A"
    assert [e["type"] for e in store.events_after(0, device_id="A")] == ["all", "mine"]
    assert [e["type"] for e in store.events_after(0, device_id=None)] == ["all"]
    every = store.events_after(0, device_id=ALL_DEVICES)
    assert [e["type"] for e in every] == ["all", "mine", "theirs"]
    assert "device_id" not in every[0] and every[2]["device_id"] == "B"


def proposal(**overrides):
    base = {"id": "p1", "run_id": "r1", "conversation_id": "c1", "device_id": "A", "tool": "device.status",
            "tool_call_id": "call_1", "args": {}, "risk": "low", "reason": "", "forced_ask": False,
            "decision": "auto", "created_at": "2026-12-22T10:00:00.000Z", "expires_at": "2099-12-22T10:00:30.000Z"}
    return {**base, **overrides}


def test_proposal_round_trip_and_pending_list(store):
    store.add_proposal(proposal(args={"x": "ğ"}, forced_ask=True))
    stored = store.get_proposal("p1")
    assert stored["args"] == {"x": "ğ"} and stored["forced_ask"] is True and stored["status"] == "pending"
    assert [p["id"] for p in store.pending_proposals("r1")] == ["p1"]
    assert [p["id"] for p in store.all_pending_proposals()] == ["p1"]


def test_resolve_proposal_is_compare_and_set(store):
    store.add_proposal(proposal())
    assert store.resolve_proposal("p1", status="ok", resolved_by="device", summary="{}") is True
    assert store.resolve_proposal("p1", status="timeout", resolved_by="gateway", summary="timeout") is False
    stored = store.get_proposal("p1")
    assert (stored["status"], stored["resolved_by"], stored["summary"]) == ("ok", "device", "{}")
    assert stored["resolved_at"] is not None and store.pending_proposals("r1") == []


def test_scrub_removes_only_that_conversations_tool_rows_and_events(store):
    keep, drop = store.create_conversation(), store.create_conversation()
    for conversation, run_id in ((keep, "rk"), (drop, "rd")):
        store._exec("INSERT INTO runs (id, conversation_id, user_message_id, assistant_message_id, model, web, "
                    "state, stage, created_at) VALUES (?, ?, 'u', 'a', 'm', 0, 'done', 'done', 'now')",
                    (run_id, conversation["id"]))
        store.add_proposal(proposal(id=f"p-{run_id}", run_id=run_id, conversation_id=conversation["id"]))
        store.append_event("tool.proposal", {"proposal_id": f"p-{run_id}", "run_id": run_id}, device_id="A")
        store.append_event("run.delta", {"run_id": run_id, "text": "x"})
    assert store.scrub_conversation_tools(drop["id"]) == 1
    assert store.get_proposal("p-rd") is None and store.get_proposal("p-rk") is not None
    assert [(e["type"], e["data"]["run_id"]) for e in store.events_after(0, device_id=ALL_DEVICES)] == [
        ("tool.proposal", "rk"), ("run.delta", "rk"), ("run.delta", "rd")]


def test_rolled_back_proposal_leaves_no_trace(store):
    with pytest.raises(RuntimeError):
        with store.transaction():
            store.add_proposal(proposal())
            store.append_event("tool.proposal", {"run_id": "r1"}, device_id="A")
            raise RuntimeError("boom")
    assert store.get_proposal("p1") is None and store.events_after(0, device_id=ALL_DEVICES) == []


def test_events_after_has_no_default_view(store):
    with pytest.raises(TypeError):
        store.events_after(0)


def seed_conversation(store, label):
    conversation = store.create_conversation(title=f"başlık {label}")
    user = store.add_message(conversation["id"], "user", f"gizli soru {label}", device_id="d1",
                             client_msg_id=f"cid-{label}-0001", request_hash="h")
    answer = store.add_message(conversation["id"], "assistant", f"gizli cevap {label}")
    store.update_message(answer["id"], sources=[{"n": 1, "title": "t", "url": "https://a.example"}])
    run = store.create_run(conversation_id=conversation["id"], user_message_id=user["id"],
                           assistant_message_id=answer["id"], model="m", web=True)
    ids = {"run_id": run["id"], "assistant_message_id": answer["id"]}
    for kind in ("run.status", "run.delta", "run.done"):
        store.append_event(kind, {**ids, "text": f"gizli {label}"})
    store.append_event("conversation.updated", {"conversation_id": conversation["id"]})
    return conversation, user, answer, run


def event_types(store):
    return [e["type"] for e in store.events_after(0, device_id=ALL_DEVICES)]


def test_purge_deleted_conversations_blanks_text_and_drops_run_events_after_the_grace(store):
    gone, user, answer, run = seed_conversation(store, "gone")
    fresh, fresh_user, fresh_answer, _ = seed_conversation(store, "fresh")
    live, live_user, live_answer, _ = seed_conversation(store, "live")
    store.delete_conversation(gone["id"])
    store.delete_conversation(fresh["id"])
    store._exec("UPDATE conversations SET deleted_at = '2026-12-20T00:00:00.000Z' WHERE id = ?", (gone["id"],))
    assert store.purge_deleted_conversations("2026-12-21T00:00:00.000Z") == 1
    assert store.purge_deleted_conversations("2026-12-21T00:00:00.000Z") == 0  # nothing left to do
    for message in (user, answer):
        row = store.get_message(message["id"])
        assert row["text"] == "" and row["sources"] == []
    assert store._one("SELECT title FROM conversations WHERE id = ?", (gone["id"],))["title"] == ""
    kept = store.get_message(user["id"])  # the row stays: a replayed client_msg_id still finds its ids
    assert kept["client_msg_id"] == "cid-gone-0001" and kept["request_hash"] == "h"
    assert store.run_for_user_message(user["id"])["id"] == run["id"]
    assert store._one("SELECT COUNT(*) AS n FROM events WHERE json_extract(data, '$.run_id') = ?",
                      (run["id"],))["n"] == 0
    # a conversation deleted less than the grace ago, and a live one, are untouched
    for message, text in ((fresh_user, "gizli soru fresh"), (live_user, "gizli soru live"),
                          (fresh_answer, "gizli cevap fresh"), (live_answer, "gizli cevap live")):
        assert store.get_message(message["id"])["text"] == text
    assert store.get_message(fresh_answer["id"])["sources"] and store.get_message(live_answer["id"])["sources"]
    assert event_types(store).count("run.delta") == 2 and event_types(store).count("conversation.updated") == 3


def test_purge_does_not_scan_the_event_log_when_nothing_is_due(store):
    """It runs on the event loop every hour; a scan per deleted conversation froze the gateway for a minute."""
    gone, *_ = seed_conversation(store, "gone")
    store.delete_conversation(gone["id"])
    store.purge_deleted_conversations("9999-01-01T00:00:00.000Z")
    statements = []
    store._conn.set_trace_callback(statements.append)
    assert store.purge_deleted_conversations("9999-01-01T00:00:00.000Z") == 0
    store._conn.set_trace_callback(None)
    assert not any("events" in statement for statement in statements)


def test_purge_never_touches_a_conversation_that_is_not_deleted(store):
    live, user, answer, _ = seed_conversation(store, "live")
    assert store.purge_deleted_conversations("9999-01-01T00:00:00.000Z") == 0
    assert store.get_message(user["id"])["text"] == "gizli soru live"
    assert event_types(store).count("run.done") == 1


def test_stale_uploads_reads_the_messages_once_not_once_per_upload(store):
    """It runs on the event loop every hour; the plan of the statement it really executes has no correlated subquery."""
    statements = []
    store._conn.set_trace_callback(statements.append)
    store.stale_uploads("2099-01-01T00:00:00.000Z")
    store._conn.set_trace_callback(None)
    [statement] = [s for s in statements if "FROM uploads" in s]
    plan = " ".join(row["detail"] for row in store._all("EXPLAIN QUERY PLAN " + statement))
    assert "SUBQUERY" in plan and "CORRELATED" not in plan


def test_version_2_database_gains_the_doctors_columns(tmp_path):
    path = tmp_path / "db.sqlite"
    store = Store(path)
    conversation = store.create_conversation()
    message = store.add_message(conversation["id"], "assistant", "eski cevap")
    store.close()
    conn = sqlite3.connect(path)
    conn.executescript("ALTER TABLE messages DROP COLUMN health; ALTER TABLE runs DROP COLUMN server; PRAGMA user_version = 2;")
    conn.close()
    store = Store(path)
    assert user_version(path) == 3 and store.get_message(message["id"])["health"] is None
    store.update_message(message["id"], health={"at": None, "error": "x"})
    assert store.get_message(message["id"])["health"] == {"at": None, "error": "x"}
    run = store.create_run(conversation_id=conversation["id"], user_message_id="u", assistant_message_id=message["id"],
                           model="m", web=False, server=True)
    assert run["server"] is True and store.get_run(run["id"])["server"] is True
    store.close()
