import sqlite3
import time

import pytest

from sisyphos_gateway.store import DEFAULT_TITLE, Store


@pytest.fixture
def store(tmp_path):
    value = Store(tmp_path / "db.sqlite")
    yield value
    value.close()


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
    assert [e["data"]["i"] for e in store.events_after(seqs[1])] == [2, 3, 4]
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
