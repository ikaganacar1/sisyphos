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
