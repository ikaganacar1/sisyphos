import dataclasses
import json
import re
from datetime import datetime

import httpx
import pytest
from fastapi.testclient import TestClient

from sisyphos_gateway import tools as tools_module
from sisyphos_gateway.api import create_app
from sisyphos_gateway.device_tools import OfferedTool
from sisyphos_gateway.prompt import FINAL_TOOLS_RULE, TOOLS_RULE, Source
from sisyphos_gateway.store import ALL_DEVICES, Store
from sisyphos_gateway.toolrun import LIMIT_EMPTY, NO_TOOL_MODEL, NO_TOOLS_OFFERED, WAITING_DETAIL
from sisyphos_gateway.tools import ToolSpec
from tests.certs import auth_headers, make_cert
from tests.helpers import new_conversation, wait_run
from tests.test_messages import send
from tests.tool_helpers import (ECHO, STATUS, TIME, TOOL_CAPS, answer, device_id, eventually, pending, phone,
                                proposal_rows, second_device, tool_events)
from tests.tool_streams import text_turn, tool_turn

ECHO_PARAMETERS = {"type": "object", "properties": {"n": {"type": "integer"}}, "additionalProperties": False}


@pytest.fixture
def settings(settings):
    settings.capabilities_file.write_text(TOOL_CAPS)
    return dataclasses.replace(settings, tool_auto_seconds=0.6, tool_ask_seconds=1.2)


def echo_tool(monkeypatch, **flags):
    monkeypatch.setitem(tools_module.REGISTRY, "test.echo",
                        ToolSpec("test.echo", "test_echo", 1, "low", "x", ECHO_PARAMETERS, **flags))


def start(client, device, text="Pilim kaç?", **body):
    conversation = new_conversation(client, device["headers"])
    ids = send(client, device["headers"], conversation["id"], text=text, tools=True, **body).json()
    return conversation, ids


def contents(request):
    return [m["content"] for m in request["messages"] if m["role"] == "tool"]


class StubSearch:
    async def gather(self, text, history, model, on_stage):
        return [Source(1, "Başlık", "https://site1.example/1", "metin")]


def test_auto_tool_round_trip_answers_with_the_result(client, ctx, device, fake):
    fake.turns = [tool_turn(("call_1", "device_status", "{}")), text_turn("Pilin %80.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        assert (proposal["tool"], proposal["decision"], proposal["forced_ask"]) == ("device.status", "auto", False)
        response = answer(client, device, ids["run_id"], proposal["id"], result={"battery_percent": 80})
        assert response.status_code == 200 and response.json() == {"accepted": True}
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done" and run["text_so_far"] == "Pilin %80."
    first, second = fake.requests[-2:]
    assert [t["function"]["name"] for t in first["tools"]] == ["device_status"] and first["tool_choice"] == "auto"
    assert first["messages"][0]["content"].endswith(TOOLS_RULE)
    echo, reply = second["messages"][-2:]
    assert echo == {"role": "assistant", "content": "", "tool_calls": [
        {"id": "call_1", "type": "function", "function": {"name": "device_status", "arguments": "{}"}}]}
    assert reply == {"role": "tool", "tool_call_id": "call_1", "name": "device_status",
                     "content": '{"status":"ok","result":{"battery_percent":80}}'}
    assert [(e["type"], e["data"].get("status")) for e in tool_events(ctx, ids["run_id"])] == [
        ("tool.proposal", None), ("tool.resolved", "ok")]
    stored = ctx.store.get_proposal(proposal["id"])
    assert (stored["status"], stored["resolved_by"], stored["summary"]) == ("ok", "device", '{"battery_percent":80}')


def test_tools_payload_lists_only_offered_tools(client, ctx, device, fake):
    fake.turns = [text_turn("Tamam.")]
    with phone(client, ctx, device, tools=(TIME,)):
        _, ids = start(client, device)
        wait_run(client, device["headers"], ids["run_id"])
    assert [t["function"]["name"] for t in fake.requests[-1]["tools"]] == ["device_time"]


def test_a_tool_of_another_version_is_not_offered_and_cannot_be_called(client, ctx, device, fake):
    status_v2 = {**STATUS, "version": 2}
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Yapılamadı.")]
    with phone(client, ctx, device, tools=(status_v2, TIME)):
        _, ids = start(client, device)
        wait_run(client, device["headers"], ids["run_id"])
    assert [t["function"]["name"] for t in fake.requests[0]["tools"]] == ["device_time"]
    assert proposal_rows(ctx, ids["run_id"]) == []
    assert contents(fake.requests[-1]) == ['{"status":"failed","error":"unknown_tool"}']


def test_the_gate_is_free_while_the_phone_decides(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Bitti.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        assert ctx.runs.gate.busy_model is None
        answer(client, device, ids["run_id"], proposal["id"], result={})
        assert wait_run(client, device["headers"], ids["run_id"])["state"] == "done"


def test_the_conversation_lock_is_held_while_the_phone_decides(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Bitti.")]
    with phone(client, ctx, device):
        conversation, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        second = send(client, device["headers"], conversation["id"], client_msg_id="msg-0002", text="Peki").json()
        state = client.get(f"/api/v1/runs/{second['run_id']}", headers=device["headers"]).json()["state"]
        assert state == "queued"
        assert ctx.store.get_run(ids["run_id"])["state"] == "running"
        answer(client, device, ids["run_id"], proposal["id"], result={})
        assert wait_run(client, device["headers"], ids["run_id"])["state"] == "done"
        assert wait_run(client, device["headers"], second["run_id"])["state"] == "done"


def test_a_timeout_tells_the_model_and_logs_it(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Telefon cevap vermedi.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        run = wait_run(client, device["headers"], ids["run_id"])
    stored = ctx.store.get_proposal(proposal["id"])
    assert (stored["status"], stored["resolved_by"]) == ("timeout", "gateway")
    assert [e["data"]["status"] for e in tool_events(ctx, ids["run_id"]) if e["type"] == "tool.resolved"] == ["timeout"]
    assert contents(fake.requests[-1]) == ['{"status":"timeout"}']
    assert run["state"] == "done" and run["text_so_far"] == "Telefon cevap vermedi."


def test_an_ask_decision_waits_longer(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=({**STATUS, "decision": "ask"},)):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        assert proposal["decision"] == "ask"
        span = (datetime.fromisoformat(proposal["expires_at"]) - datetime.fromisoformat(proposal["created_at"]))
        assert span.total_seconds() == pytest.approx(1.2, abs=0.05)
        waiting = [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.status"
                   and e["data"]["stage"] == "waiting_tool"]
        assert [e["data"]["detail"] for e in waiting] == [WAITING_DETAIL]
        answer(client, device, ids["run_id"], proposal["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])


def test_a_web_run_forces_ask(client, ctx, device, fake):
    ctx.runs._search = StubSearch()
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device, web=True)
        proposal = pending(ctx, ids["run_id"])
        assert proposal["forced_ask"] is True and proposal["decision"] == "ask"
        answer(client, device, ids["run_id"], proposal["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])


def test_a_device_without_socket_gets_unavailable_without_a_proposal_event(client, ctx, device, fake, monkeypatch):
    offer = {"device.status": OfferedTool("device.status", 1, "auto")}
    monkeypatch.setattr(ctx.device_tools, "offered", lambda _id: offer)
    monkeypatch.setattr(ctx.device_tools, "is_connected", lambda _id: False)
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Telefona ulaşılamadı.")]
    _, ids = start(client, device)
    run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done"
    [row] = proposal_rows(ctx, ids["run_id"])
    assert (row["status"], row["resolved_by"]) == ("unavailable", "gateway")
    assert [(e["type"], e["data"]["status"]) for e in tool_events(ctx, ids["run_id"])] == [
        ("tool.resolved", "unavailable")]
    assert contents(fake.requests[-1]) == ['{"status":"unavailable"}']


def test_a_model_without_tools_runs_plain(client, ctx, device, fake):
    with phone(client, ctx, device):
        _, ids = start(client, device, model="qwen3.8-27b")
        wait_run(client, device["headers"], ids["run_id"])
    assert "tools" not in fake.requests[-1] and "tool_choice" not in fake.requests[-1]
    queued = [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.status" and e["data"]["stage"] == "queued"]
    assert NO_TOOL_MODEL in queued[0]["data"]["detail"]


def test_a_phone_that_offers_nothing_runs_plain(client, ctx, device, fake):
    _, ids = start(client, device)
    wait_run(client, device["headers"], ids["run_id"])
    assert "tools" not in fake.requests[-1]
    queued = [e for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.status" and e["data"]["stage"] == "queued"]
    assert queued[0]["data"]["detail"] == NO_TOOLS_OFFERED


def test_two_calls_in_one_turn_are_proposed_one_after_the_other(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}"), ("c2", "device_time", "{}")), text_turn("Hepsi tamam.")]
    with phone(client, ctx, device, tools=(STATUS, TIME)):
        _, ids = start(client, device)
        first = pending(ctx, ids["run_id"])
        assert first["tool"] == "device.status" and len(ctx.store.pending_proposals(ids["run_id"])) == 1
        answer(client, device, ids["run_id"], first["id"], result={"a": 1})
        second = pending(ctx, ids["run_id"])
        assert second["tool"] == "device.time" and second["id"] != first["id"]
        answer(client, device, ids["run_id"], second["id"], result={"b": 2})
        wait_run(client, device["headers"], ids["run_id"])
    messages = fake.requests[-1]["messages"]
    echo = messages[-3]
    assert [c["id"] for c in echo["tool_calls"]] == ["c1", "c2"]
    assert [(m["tool_call_id"], m["name"]) for m in messages[-2:]] == [("c1", "device_status"), ("c2", "device_time")]


def test_unknown_tools_and_extra_fields_fail_without_a_proposal(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "calendar_list_events", "{}"), ("c2", "device_status", '{"x": 1}')),
                  text_turn("Yapılamadı.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        wait_run(client, device["headers"], ids["run_id"])
    assert proposal_rows(ctx, ids["run_id"]) == []
    assert contents(fake.requests[-1]) == ['{"status":"failed","error":"unknown_tool"}',
                                           '{"status":"failed","error":"invalid_arguments"}']


def test_a_truncated_turn_fails_its_calls_without_a_proposal(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}"), finish_reason="length"), text_turn("Kesildi.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        wait_run(client, device["headers"], ids["run_id"])
    assert proposal_rows(ctx, ids["run_id"]) == []
    assert contents(fake.requests[-1]) == ['{"status":"failed","error":"truncated"}']


def test_a_deeply_nested_call_fails_invalid_json_and_the_run_continues(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "[" * 10_000)), text_turn("Yapılamadı.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done"
    assert contents(fake.requests[-1]) == ['{"status":"failed","error":"invalid_json"}']


def test_the_same_call_twice_in_a_run_is_refused(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), tool_turn(("c2", "device_status", "{}")),
                  text_turn("Bitti.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        answer(client, device, ids["run_id"], proposal["id"], result={"battery_percent": 1})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done" and len(proposal_rows(ctx, ids["run_id"])) == 1
    assert contents(fake.requests[-1])[-1] == '{"status":"failed","error":"duplicate"}'


def test_the_sixth_proposal_is_refused_and_later_turns_cannot_call_tools(client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch)
    fake.turns = [tool_turn(*[(f"c{i}", "test_echo", json.dumps({"n": i})) for i in range(6)]), text_turn("tamam")]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        for index in range(5):
            answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={"n": index})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done" and len(proposal_rows(ctx, ids["run_id"])) == 5
    assert contents(fake.requests[-1])[-1] == '{"status":"failed","error":"limit"}'
    last = fake.requests[-1]
    assert "tools" not in last and "tool_choice" not in last
    assert [m["role"] for m in last["messages"]].count("system") == 1
    assert last["messages"][0]["content"].endswith(FINAL_TOOLS_RULE)
    assert "tools" in fake.requests[-2]


def test_the_fifth_model_turn_cannot_call_tools(client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch)
    fake.turns = [tool_turn((f"c{n}", "test_echo", json.dumps({"n": n}))) for n in range(1, 6)]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        for _ in range(4):
            answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert len(fake.requests) == 5
    for request in fake.requests[:4]:
        assert request["tool_choice"] == "auto"
    last = fake.requests[4]
    assert "tools" not in last and "tool_choice" not in last
    assert last["messages"][0]["content"].endswith(FINAL_TOOLS_RULE)
    assert len(proposal_rows(ctx, ids["run_id"])) == 4  # the scripted call of the last turn was dropped
    assert run["state"] == "error" and run["error"] == {"code": "empty_completion", "message": LIMIT_EMPTY}


LEAK = ("to=device_status<|message|><atem:function_calls><atem:invoke name=\"device_status\">"
        "</atem:invoke></atem:function_calls>")


def test_a_leaked_call_on_the_last_turn_ends_empty(client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch)
    fake.turns = [tool_turn((f"c{n}", "test_echo", json.dumps({"n": n}))) for n in range(1, 5)] + [text_turn(LEAK)]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        for _ in range(4):
            answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "error" and run["error"] == {"code": "empty_completion", "message": LIMIT_EMPTY}


def test_a_preamble_does_not_make_an_empty_final_turn_a_done_run(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}"), text="Bakıyorum"), text_turn("")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "error" and run["error"]["code"] == "empty_completion"
    assert run["text_so_far"] == "Bakıyorum"


def test_a_preamble_plus_a_markup_only_forced_final_turn_ends_with_the_limit_message(
        client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch)
    fake.turns = [tool_turn(("c1", "test_echo", '{"n": 1}'), text="Bakıyorum")] + [
        tool_turn((f"c{n}", "test_echo", json.dumps({"n": n}))) for n in range(2, 5)] + [text_turn(LEAK)]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        for _ in range(4):
            answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "error" and run["error"] == {"code": "empty_completion", "message": LIMIT_EMPTY}


def test_leaked_markup_is_stripped_from_the_saved_answer(client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch)
    fake.turns = [tool_turn((f"c{n}", "test_echo", json.dumps({"n": n}))) for n in range(1, 5)] + [
        text_turn("Pil %80.\n\n" + LEAK)]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        for _ in range(4):
            answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done" and run["text_so_far"] == "Pil %80."


def test_conversational_text_of_a_tool_turn_is_streamed_and_kept(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}"), text="Bakıyorum."), text_turn("Pilin %80.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        assert proposal["reason"] == "Bakıyorum."
        answer(client, device, ids["run_id"], proposal["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["text_so_far"] == "Bakıyorum.\n\nPilin %80."
    deltas = "".join(e["data"]["text"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.delta")
    assert deltas == "Bakıyorum.\n\nPilin %80."
    assert fake.requests[-1]["messages"][-2]["content"] == "Bakıyorum."


def test_results_are_idempotent_per_proposal(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        assert answer(client, device, ids["run_id"], proposal["id"], result={"a": 1}).status_code == 200
        assert answer(client, device, ids["run_id"], proposal["id"], result={"a": 1}).status_code == 200
        assert answer(client, device, ids["run_id"], proposal["id"], status="denied").status_code == 200
        wait_run(client, device["headers"], ids["run_id"])
    assert ctx.store.get_proposal(proposal["id"])["status"] == "ok"
    assert [e["data"]["status"] for e in tool_events(ctx, ids["run_id"]) if e["type"] == "tool.resolved"] == ["ok"]


def test_a_result_after_the_timeout_is_409_proposal_expired(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        eventually(lambda: ctx.store.get_proposal(proposal["id"])["status"] == "timeout")
        response = answer(client, device, ids["run_id"], proposal["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])
    assert response.status_code == 409 and response.json()["error"]["code"] == "proposal_expired"


def test_a_result_past_the_deadline_is_refused_even_before_the_timer_fires(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        ctx.store._exec("UPDATE tool_proposals SET expires_at = '2020-01-01T00:00:00.000Z' WHERE id = ?",
                        (proposal["id"],))
        assert client.get(f"/api/v1/runs/{ids['run_id']}", headers=device["headers"]).json()["pending_proposals"] == []
        response = answer(client, device, ids["run_id"], proposal["id"], result={"battery_percent": 80})
        assert response.status_code == 409 and response.json()["error"]["code"] == "proposal_expired"
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done"
    assert ctx.store.get_proposal(proposal["id"])["status"] == "timeout"
    assert [e["data"]["status"] for e in tool_events(ctx, ids["run_id"]) if e["type"] == "tool.resolved"] == [
        "timeout"]
    assert contents(fake.requests[-1]) == ['{"status":"timeout"}']


def test_a_result_for_another_devices_run_is_404_run_not_found(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    _, other = second_device(ctx)
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        response = client.post(f"/api/v1/runs/{ids['run_id']}/tool-results", headers=other,
                               json={"proposal_id": proposal["id"], "status": "ok", "result": {}})
        assert response.status_code == 404 and response.json()["error"]["code"] == "run_not_found"
        assert ctx.store.get_proposal(proposal["id"])["status"] == "pending"
        answer(client, device, ids["run_id"], proposal["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])


def test_a_result_for_an_unknown_proposal_is_404_proposal_not_found(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        response = answer(client, device, ids["run_id"], "no-such-proposal", result={})
        assert response.status_code == 404 and response.json()["error"]["code"] == "proposal_not_found"
        answer(client, device, ids["run_id"], proposal["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])


def test_a_result_with_a_bad_status_is_422(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        response = answer(client, device, ids["run_id"], proposal["id"], status="timeout")
        assert response.status_code == 422 and response.json()["error"]["code"] == "invalid_request"
        answer(client, device, ids["run_id"], proposal["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])


def test_a_deeply_nested_result_body_is_422_and_an_oversized_one_413(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        url = f"/api/v1/runs/{ids['run_id']}/tool-results"
        head = '{"proposal_id":"%s","status":"ok","result":' % proposal["id"]
        deep = client.post(url, content=head + "[" * 20_000 + "]" * 20_000 + "}", headers={
            **device["headers"], "content-type": "application/json"})
        assert deep.status_code == 422 and deep.json()["error"]["code"] == "invalid_request"
        big = client.post(url, content=head + '"' + "x" * 70_000 + '"}', headers={
            **device["headers"], "content-type": "application/json"})
        assert big.status_code == 413 and big.json()["error"]["code"] == "too_large"
        assert answer(client, device, ids["run_id"], proposal["id"], result={}).status_code == 200
        wait_run(client, device["headers"], ids["run_id"])


def test_a_large_result_is_bounded_before_the_model_sees_it(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        answer(client, device, ids["run_id"], proposal["id"], result={"x": "ğ" * 20000})
        wait_run(client, device["headers"], ids["run_id"])
    body = json.loads(contents(fake.requests[-1])[0])
    assert body["status"] == "ok" and body["result"]["truncated"] is True
    compact = json.dumps(body["result"], ensure_ascii=False, separators=(",", ":"))
    assert len(compact.encode()) <= 16384


def test_raw_results_of_sensitive_tools_are_never_stored(client, ctx, device, fake, settings, monkeypatch):
    echo_tool(monkeypatch, sensitive=True)
    fake.turns = [tool_turn(("c1", "test_echo", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        answer(client, device, ids["run_id"], proposal["id"], result={"secret": "GİZLİ-987"})
        assert wait_run(client, device["headers"], ids["run_id"])["state"] == "done"
    assert "GİZLİ-987" in contents(fake.requests[-1])[0]  # the model did see it
    assert "GİZLİ-987" not in json.dumps(ctx.store.events_after(0, device_id=ALL_DEVICES), ensure_ascii=False)
    assert "GİZLİ-987" not in json.dumps(proposal_rows(ctx, ids["run_id"]), ensure_ascii=False)
    assert "GİZLİ-987".encode() not in settings.db_path.read_bytes()
    assert ctx.store.get_proposal(proposal["id"])["summary"] == "ok, 24 bayt"


def test_pending_proposals_only_for_the_owner_device(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    _, other = second_device(ctx)
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        mine = client.get(f"/api/v1/runs/{ids['run_id']}", headers=device["headers"]).json()["pending_proposals"]
        assert len(mine) == 1 and set(mine[0]) == {
            "proposal_id", "run_id", "conversation_id", "assistant_message_id", "tool", "args", "risk", "reason",
            "expires_at", "forced_ask", "server_time"}
        assert mine[0]["proposal_id"] == proposal["id"]
        server_time = mine[0]["server_time"]
        assert re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z", server_time)  # same shape as expires_at
        assert re.sub(r"\d", "0", server_time) == re.sub(r"\d", "0", mine[0]["expires_at"])
        assert proposal["created_at"] <= server_time < mine[0]["expires_at"]
        assert mine[0]["assistant_message_id"] == ids["assistant_message_id"]
        [event] = [e for e in tool_events(ctx, ids["run_id"]) if e["type"] == "tool.proposal"]
        assert "server_time" not in event["data"]  # only the REST view carries the gateway's clock
        theirs = client.get(f"/api/v1/runs/{ids['run_id']}", headers=other).json()["pending_proposals"]
        assert theirs == []
        answer(client, device, ids["run_id"], proposal["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["pending_proposals"] == []


def test_tool_events_are_never_sent_to_another_device(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    other_id, _ = second_device(ctx)
    with phone(client, ctx, device):
        _, ids = start(client, device)
        answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])
    assert tool_events(ctx, ids["run_id"])
    assert [e for e in ctx.store.events_after(0, device_id=other_id) if e["type"].startswith("tool.")] == []
    mine = ctx.store.events_after(0, device_id=device_id(ctx, device))
    assert [e["type"] for e in mine if e["type"].startswith("tool.")] == ["tool.proposal", "tool.resolved"]


def test_a_failure_right_after_the_proposal_never_leaves_a_pending_row(client, ctx, device, fake, monkeypatch):
    real_status = ctx.runs._status

    def failing_status(run, stage, detail):
        if stage == "waiting_tool":
            raise RuntimeError("boom")
        real_status(run, stage, detail)

    monkeypatch.setattr(ctx.runs, "_status", failing_status)
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "error" and run["error"]["code"] == "internal_error"
    [row] = proposal_rows(ctx, ids["run_id"])
    assert row["status"] == "unavailable"
    assert ctx.store.pending_proposals(ids["run_id"]) == [] and ctx.store.all_pending_proposals() == []
    assert [e["data"]["status"] for e in tool_events(ctx, ids["run_id"]) if e["type"] == "tool.resolved"] == [
        "unavailable"]


def test_cancel_while_waiting_ends_the_run_and_the_proposal(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=({**STATUS, "decision": "ask"},)):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        assert client.post(f"/api/v1/runs/{ids['run_id']}/cancel", headers=device["headers"]).status_code == 200
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "cancelled"
    assert ctx.store.get_proposal(proposal["id"])["status"] == "cancelled"
    resolved = [e["data"]["status"] for e in tool_events(ctx, ids["run_id"]) if e["type"] == "tool.resolved"]
    assert resolved == ["cancelled"]


def test_leaked_markup_is_stripped_on_the_cancel_and_error_paths_too(client, ctx, device, fake, monkeypatch):
    fake.turns = [tool_turn(("c1", "device_status", "{}"), text="Bakıyorum\n" + LEAK), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=({**STATUS, "decision": "ask"},)):
        _, ids = start(client, device)
        pending(ctx, ids["run_id"])
        client.post(f"/api/v1/runs/{ids['run_id']}/cancel", headers=device["headers"])
        cancelled = wait_run(client, device["headers"], ids["run_id"])
    assert cancelled["state"] == "cancelled" and cancelled["text_so_far"] == "Bakıyorum"

    echo_tool(monkeypatch)
    fake.turns = [tool_turn(("c1", "test_echo", '{"n": 1}'), text="Bakıyorum")] + [
        tool_turn((f"c{n}", "test_echo", json.dumps({"n": n}))) for n in range(2, 5)] + [text_turn(LEAK)]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device, client_msg_id="msg-0002")
        for _ in range(4):
            answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        failed = wait_run(client, device["headers"], ids["run_id"])
    assert failed["state"] == "error" and failed["text_so_far"] == "Bakıyorum"


def test_deleting_the_conversation_scrubs_its_tool_rows_and_events(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=({**STATUS, "decision": "ask"},)):
        conversation, ids = start(client, device)
        pending(ctx, ids["run_id"])
        deleted = client.delete(f"/api/v1/conversations/{conversation['id']}", headers=device["headers"])
        assert deleted.status_code == 204
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "cancelled"
    assert proposal_rows(ctx, ids["run_id"]) == [] and tool_events(ctx, ids["run_id"]) == []


def test_deleting_the_conversation_tells_the_phone_its_pending_proposal_is_cancelled(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=({**STATUS, "decision": "ask"},)) as ws:
        conversation, ids = start(client, device)
        pending(ctx, ids["run_id"])
        assert client.delete(f"/api/v1/conversations/{conversation['id']}",
                             headers=device["headers"]).status_code == 204
        seen = []
        while not seen or seen[-1]["type"] != "tool.resolved":
            seen.append(ws.receive_json())
        wait_run(client, device["headers"], ids["run_id"])
    proposal, resolved = [e for e in seen if e["type"].startswith("tool.")]
    assert proposal["type"] == "tool.proposal"
    assert resolved == {**resolved, "type": "tool.resolved", "data": {
        "proposal_id": proposal["data"]["proposal_id"], "run_id": ids["run_id"], "status": "cancelled"}}
    assert proposal_rows(ctx, ids["run_id"]) == [] and tool_events(ctx, ids["run_id"]) == []


def test_recover_marks_pending_proposals_unavailable(client, ctx, device):
    mine = device_id(ctx, device)
    conversation = ctx.store.create_conversation()
    user = ctx.store.add_message(conversation["id"], "user", "x")
    assistant = ctx.store.add_message(conversation["id"], "assistant", "", status="pending")
    run = ctx.store.create_run(conversation_id=conversation["id"], user_message_id=user["id"],
                               assistant_message_id=assistant["id"], model="muse-fast", web=False, tools=True,
                               device_id=mine)
    ctx.store.update_run(run["id"], state="running", stage="waiting_tool")
    ctx.store.add_proposal({"id": "p-1", "run_id": run["id"], "conversation_id": conversation["id"],
                            "device_id": mine, "tool": "device.status", "tool_call_id": "c1", "args": {},
                            "risk": "low", "reason": "", "forced_ask": False, "decision": "auto",
                            "created_at": "2026-12-22T10:00:00.000Z", "expires_at": "2026-12-22T10:00:30.000Z"})
    client.portal.call(ctx.runs.recover)
    stored = ctx.store.get_proposal("p-1")
    assert (stored["status"], stored["resolved_by"]) == ("unavailable", "gateway")
    [event] = [e for e in ctx.store.events_after(0, device_id=mine) if e["type"] == "tool.resolved"]
    assert event["data"] == {"proposal_id": "p-1", "run_id": run["id"], "status": "unavailable"}
    assert ctx.store.get_run(run["id"])["state"] == "error"


def test_shutdown_while_waiting_marks_the_proposal_unavailable(settings, fake):
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    cert = make_cert("shutdown-phone")
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with TestClient(app) as client:
        ctx = client.app.state.ctx
        ctx.store.add_device("shutdown-phone", cert["sha256"], cert["serial"])
        device = {"cert": cert, "headers": auth_headers(cert)}
        with phone(client, ctx, device):
            _, ids = start(client, device)
            proposal = pending(ctx, ids["run_id"])
    store = Store(settings.db_path)
    try:
        assert store.get_proposal(proposal["id"])["status"] == "unavailable"
        run = store.get_run(ids["run_id"])
        assert (run["state"], run["error_code"]) == ("error", "gateway_restarted")
    finally:
        store.close()


def test_a_model_swapped_out_while_waiting_is_loaded_again(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        fake.states["muse-fast"] = "unloaded"
        answer(client, device, ids["run_id"], proposal["id"], result={})
        run = wait_run(client, device["headers"], ids["run_id"])
    events = ctx.store.events_after(0, device_id=ALL_DEVICES)
    resolved = next(i for i, e in enumerate(events) if e["type"] == "tool.resolved")
    after = events[resolved:]
    assert any(e["type"] == "run.status" and e["data"]["stage"] == "loading_model" for e in after)
    assert any(e["type"] == "model.state" and e["data"]["state"] == "loading" for e in after)
    assert run["state"] == "done"


def test_an_untrusted_ok_result_taints_the_rest_of_the_run(client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch, untrusted=True)
    fake.turns = [tool_turn(("c1", "test_echo", '{"n": 1}')), tool_turn(("c2", "device_status", "{}")),
                  text_turn("Tamam.")]
    with phone(client, ctx, device, tools=(ECHO, STATUS)):
        _, ids = start(client, device)
        first = pending(ctx, ids["run_id"])
        assert first["forced_ask"] is False
        answer(client, device, ids["run_id"], first["id"], result={"text": "dış metin"})
        second = pending(ctx, ids["run_id"], 0)
        assert second["id"] != first["id"] and second["forced_ask"] is True
        answer(client, device, ids["run_id"], second["id"], result={})
        wait_run(client, device["headers"], ids["run_id"])
    assert ctx.store.get_message(ids["assistant_message_id"])["tainted"] is True


def test_a_sensitive_ok_result_marks_the_answer_sensitive_origin(client, ctx, device, fake, monkeypatch):
    echo_tool(monkeypatch, sensitive=True)
    fake.turns = [tool_turn(("c1", "test_echo", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device, tools=(ECHO,)):
        _, ids = start(client, device)
        answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={"a": 1})
        wait_run(client, device["headers"], ids["run_id"])
    answer_row = ctx.store.get_message(ids["assistant_message_id"])
    assert answer_row["sensitive_origin"] is True and answer_row["tainted"] is False


def stages(ctx, run_id):
    return [(e["data"]["stage"], e["data"]["detail"]) for e in ctx.store.events_after(0, device_id=ALL_DEVICES)
            if e["type"] == "run.status" and e["data"]["run_id"] == run_id]


def test_a_run_that_waits_for_the_gate_after_the_phone_answered_says_so(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}"))]  # then the plain reply, slowly
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        other = new_conversation(client, device["headers"])
        fake.delay = 0.4
        busy = send(client, device["headers"], other["id"], client_msg_id="busy-0001", model="qwen3.8-27b").json()
        eventually(lambda: ctx.runs.gate.busy_model == "qwen3.8-27b")
        answer(client, device, ids["run_id"], proposal["id"], result={})
        assert wait_run(client, device["headers"], ids["run_id"], timeout=10)["state"] == "done"
        wait_run(client, device["headers"], busy["run_id"])
    waiting = stages(ctx, ids["run_id"])
    assert ("queued", "Sırada bekliyor.") in waiting
    position = waiting.index(("queued", "Sırada bekliyor."))
    assert waiting[position - 1][0] == "waiting_tool" and waiting[position + 1][0] == "generating"
    assert waiting.count(("queued", "Sırada bekliyor.")) == 1


def test_a_free_gate_publishes_nothing_extra_after_the_phone_answered(client, ctx, device, fake):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Bitti.")]
    with phone(client, ctx, device):
        _, ids = start(client, device)
        answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        assert wait_run(client, device["headers"], ids["run_id"])["state"] == "done"
    assert [stage for stage, _ in stages(ctx, ids["run_id"])].count("queued") == 1  # the one at the start
    assert ("queued", "Sırada bekliyor.") not in stages(ctx, ids["run_id"])


def test_a_tool_result_is_delivered_and_wakes_the_run_only_after_it_is_committed(client, ctx, device, fake,
                                                                                  monkeypatch):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Bitti.")]
    depths = {}
    deliver, resolve = ctx.bus.deliver, ctx.runs._broker.resolve

    def watched_deliver(event):
        if event["type"] == "tool.resolved":
            depths["event"] = ctx.store._depth
        return deliver(event)

    def watched_resolve(proposal_id, outcome):
        depths["wake"] = ctx.store._depth
        return resolve(proposal_id, outcome)

    monkeypatch.setattr(ctx.bus, "deliver", watched_deliver)
    monkeypatch.setattr(ctx.runs._broker, "resolve", watched_resolve)
    with phone(client, ctx, device):
        _, ids = start(client, device)
        answer(client, device, ids["run_id"], pending(ctx, ids["run_id"])["id"], result={})
        assert wait_run(client, device["headers"], ids["run_id"])["state"] == "done"
    assert depths == {"event": 0, "wake": 0}  # no transaction open: both happen after the commit


def test_a_late_tool_result_settles_timeout_and_delivers_after_the_commit(client, ctx, device, fake, monkeypatch):
    fake.turns = [tool_turn(("c1", "device_status", "{}")), text_turn("Bitti.")]
    depths = []
    deliver = ctx.bus.deliver
    monkeypatch.setattr(ctx.bus, "deliver", lambda event: (
        depths.append(ctx.store._depth) if event["type"] == "tool.resolved" else None, deliver(event))[1])
    with phone(client, ctx, device):
        _, ids = start(client, device)
        proposal = pending(ctx, ids["run_id"])
        ctx.store._exec("UPDATE tool_proposals SET expires_at = '2000-01-01T00:00:00.000Z' WHERE id = ?",
                        (proposal["id"],))
        late = answer(client, device, ids["run_id"], proposal["id"], result={})
        assert late.status_code == 409 and late.json()["error"]["code"] == "proposal_expired"
        assert wait_run(client, device["headers"], ids["run_id"])["state"] == "done"
    assert depths == [0]
