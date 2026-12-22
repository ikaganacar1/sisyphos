from sisyphos_gateway.runs import request_hash
from sisyphos_gateway.search import WebSearch
from tests.helpers import new_conversation, wait_run
from tests.test_messages import send
from tests.test_web_search import FakeReader, FakeSearxng, add_document, hit

CONVERSATION = "01JFCONVERSATION0000000000"


def test_request_hash_without_tools_is_the_pre_p4a_value():
    # computed on the base commit 6448d5f
    assert request_hash(CONVERSATION, "Pilim kaç?", None, False, []) == (
        "4d1aadb22be1c23eb0577f4de131a01a5a19eb5d50e75939b95190332a4dd1dc")
    assert request_hash(CONVERSATION, "Pilim kaç?", "muse-fast", True, ["01JFUPLOAD00000000000000000"]) == (
        "a3ed4c459da1466bfc2fa64747d8880257ec25510c1ef2a441c830cb6cd4c0de")
    assert request_hash(CONVERSATION, "Pilim kaç?", None, False, [], tools=False) == request_hash(
        CONVERSATION, "Pilim kaç?", None, False, [])


def test_request_hash_with_tools_differs():
    with_tools = request_hash(CONVERSATION, "x", None, False, [], tools=True)
    assert with_tools != request_hash(CONVERSATION, "x", None, False, [])


def web_search(ctx):
    return WebSearch(FakeSearxng([hit(1)]), FakeReader(), ctx.runs._upstream, ctx.catalog.capabilities)


def finish(client, device, conversation_id, n, **body):
    ids = send(client, device["headers"], conversation_id, client_msg_id=f"taint-{n:04d}", **body).json()
    return ids, wait_run(client, device["headers"], ids["run_id"])


def flags(ctx, ids):
    user = ctx.store.get_message(ids["user_message_id"])
    answer = ctx.store.get_message(ids["assistant_message_id"])
    return user["tainted"], answer["tainted"], answer["sensitive_origin"]


def test_tools_false_replays_a_request_without_the_key(client, device):
    conversation = new_conversation(client, device["headers"])
    first, _ = finish(client, device, conversation["id"], 1)
    again = send(client, device["headers"], conversation["id"], client_msg_id="taint-0001", tools=False)
    assert again.status_code == 202 and again.json()["run_id"] == first["run_id"]


def test_tools_true_does_not_replay_a_plain_request(client, device):
    conversation = new_conversation(client, device["headers"])
    finish(client, device, conversation["id"], 1)
    again = send(client, device["headers"], conversation["id"], client_msg_id="taint-0001", tools=True)
    assert again.status_code == 409 and again.json()["error"]["code"] == "idempotency_conflict"


def test_run_records_the_tools_flag_and_the_device(client, device, ctx):
    conversation = new_conversation(client, device["headers"])
    with_tools, _ = finish(client, device, conversation["id"], 1, tools=True)
    plain, _ = finish(client, device, conversation["id"], 2)
    owner = ctx.store.list_devices()[0]["id"]
    run = ctx.store.get_run(with_tools["run_id"])
    assert run["tools"] is True and run["device_id"] == owner
    assert ctx.store.get_run(plain["run_id"])["tools"] is False


def test_a_message_with_an_attachment_is_tainted(client, device, ctx):
    add_document(ctx, "DOCT", 10)
    conversation = new_conversation(client, device["headers"])
    ids, run = finish(client, device, conversation["id"], 1, attachments=["DOCT"])
    assert run["state"] == "done"
    assert flags(ctx, ids) == (True, True, False)


def test_a_web_run_taints_its_answer(client, device, ctx):
    ctx.runs._search = web_search(ctx)
    conversation = new_conversation(client, device["headers"])
    ids, _ = finish(client, device, conversation["id"], 1, web=True)
    assert flags(ctx, ids) == (False, True, False)


def test_a_plain_run_after_a_tainted_turn_is_tainted(client, device, ctx):
    ctx.runs._search = web_search(ctx)
    conversation = new_conversation(client, device["headers"])
    finish(client, device, conversation["id"], 1, web=True)
    ids, _ = finish(client, device, conversation["id"], 2)
    assert flags(ctx, ids) == (False, True, False)


def test_a_plain_conversation_stays_clean(client, device, ctx):
    conversation = new_conversation(client, device["headers"])
    first, _ = finish(client, device, conversation["id"], 1)
    second, _ = finish(client, device, conversation["id"], 2)
    assert flags(ctx, first) == flags(ctx, second) == (False, False, False)


def test_taint_is_kept_when_the_run_fails(client, device, ctx, fake):
    ctx.runs._search = web_search(ctx)
    fake.fail_with = (500, "x")
    conversation = new_conversation(client, device["headers"])
    ids, run = finish(client, device, conversation["id"], 1, web=True)
    assert run["state"] == "error"
    assert ctx.store.get_message(ids["assistant_message_id"])["tainted"] is True


def sensitive_turn(client, device, ctx, fake, conversation_id):
    fake.reply = ["GİZLİ-123"]
    ids, _ = finish(client, device, conversation_id, 1)
    ctx.store.update_message(ids["assistant_message_id"], sensitive_origin=True)
    return ids


def test_sensitive_origin_answers_stay_out_of_the_search_rewrite(client, device, ctx, fake):
    conversation = new_conversation(client, device["headers"])
    sensitive_turn(client, device, ctx, fake, conversation["id"])
    ctx.runs._search = web_search(ctx)
    fake.reply = ["sorgu metni"]
    _, run = finish(client, device, conversation["id"], 2, web=True)
    assert run["state"] == "done"
    rewrite = fake.requests[-2]
    assert "GİZLİ-123" not in "".join(str(m["content"]) for m in rewrite["messages"])


def test_an_answer_after_sensitive_context_is_sensitive_origin(client, device, ctx, fake):
    conversation = new_conversation(client, device["headers"])
    sensitive_turn(client, device, ctx, fake, conversation["id"])
    ids, _ = finish(client, device, conversation["id"], 2)
    assert flags(ctx, ids)[2] is True


def test_message_views_carry_the_taint_but_not_the_sensitive_origin(client, device, ctx):
    """The phone's own check needs the taint for history it did not write itself; sensitive_origin is the gateway's."""
    conversation = new_conversation(client, device["headers"])
    finish(client, device, conversation["id"], 1)
    detail = client.get(f"/api/v1/conversations/{conversation['id']}", headers=device["headers"]).json()
    for message in detail["messages"]:
        assert set(message) == {"id", "role", "text", "model", "status", "sources", "attachments", "created_at",
                                "text_length", "run_id", "error", "tainted", "health"}


def test_request_hash_with_external_differs_and_false_is_the_old_value():
    assert request_hash(CONVERSATION, "x", None, False, [], external=False) == request_hash(
        CONVERSATION, "x", None, False, [])
    external = request_hash(CONVERSATION, "x", None, False, [], external=True)
    assert external != request_hash(CONVERSATION, "x", None, False, [])
    assert external != request_hash(CONVERSATION, "x", None, False, [], tools=True)
    assert external != request_hash(CONVERSATION, "x", None, False, [], tools=True, external=True)


def test_an_external_message_is_tainted_and_its_answer_inherits_it(client, device, ctx):
    conversation = new_conversation(client, device["headers"])
    plain, _ = finish(client, device, conversation["id"], 1)
    assert flags(ctx, plain) == (False, False, False)
    external, _ = finish(client, device, conversation["id"], 2, external=True)
    assert flags(ctx, external) == (True, True, False)
    later, _ = finish(client, device, conversation["id"], 3)  # the tainted history makes the next run tainted
    assert flags(ctx, later) == (False, True, False)


def test_external_false_replays_a_request_without_the_key_and_true_does_not(client, device):
    conversation = new_conversation(client, device["headers"])
    first, _ = finish(client, device, conversation["id"], 1)
    again = send(client, device["headers"], conversation["id"], client_msg_id="taint-0001", external=False)
    assert again.status_code == 202 and again.json()["run_id"] == first["run_id"]
    conflict = send(client, device["headers"], conversation["id"], client_msg_id="taint-0001", external=True)
    assert conflict.status_code == 409 and conflict.json()["error"]["code"] == "idempotency_conflict"
