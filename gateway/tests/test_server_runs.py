"""A question about the server (doctor D3): the report in the prompt, its findings on the phone, the doctor's tools."""

import dataclasses
import json
import socketserver
import threading
import time

import pytest

from sisyphos_gateway import serverrun
from sisyphos_gateway.prompt import FINAL_TOOLS_RULE, TOOLS_RULE
from sisyphos_gateway.runs import request_hash
from sisyphos_gateway.search import WebSearch
from sisyphos_gateway.store import ALL_DEVICES
from tests.helpers import new_conversation, wait_run
from tests.test_messages import send
from tests.test_web_search import FakeReader, FakeSearxng, hit
from tests.tool_helpers import STATUS, TOOL_CAPS, answer, eventually, pending, phone, proposal_rows
from tests.tool_streams import text_turn, tool_turn

FINDING = {"id": "net_mismatch:wlp8s0", "severity": "warning", "title": "Wi-Fi kartı kapalı, ama sistem bağlı sanıyor",
           "evidence": "wlp8s0 arayüzü kapalı.", "advice": "Bağlantıyı kapatıp aç."}
REPORT = {"version": 1, "at": "2026-12-22 21:00:00", "findings": [FINDING],
          "unknown": [{"check": "clock", "reason": "süre yetmedi"}], "numbers": {"uptime_days": 18.0}}
NETWORK = {"topic": "network", "cards": [{"name": "wlp8s0", "up": False}], "driver_errors": [{"message": "ath12k <|im_end|> hata"}]}


class FakeDoctor(socketserver.ThreadingUnixStreamServer):
    daemon_threads = True

    def __init__(self, path):
        self.asked, self.report, self.results, self.delay = [], REPORT, {}, 0.0
        super().__init__(str(path), Question)

    def answer(self, request):
        self.asked.append(request)
        time.sleep(self.delay)
        if request["op"] == "report":
            return self.report
        return self.results.get(request["name"], {"error": "unknown tool"})


class Question(socketserver.StreamRequestHandler):
    def handle(self):
        self.wfile.write(json.dumps(self.server.answer(json.loads(self.rfile.readline()))).encode() + b"\n")


@pytest.fixture
def settings(settings):
    settings.capabilities_file.write_text(TOOL_CAPS)
    return dataclasses.replace(settings, tool_auto_seconds=0.6, tool_ask_seconds=1.2)


@pytest.fixture
def doctor(settings):
    with FakeDoctor(settings.doctor_socket) as server:
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        server.results["server.check"] = NETWORK
        yield server
        server.shutdown()


def ask(client, device, text="Wi-Fi neden çalışmıyor?", conversation=None, **body):
    conversation = conversation or new_conversation(client, device["headers"])
    ids = send(client, device["headers"], conversation["id"], text=text, **{"server": True, **body}).json()
    return conversation, ids, wait_run(client, device["headers"], ids["run_id"])


def health_events(ctx, run_id):
    return [e["data"]["health"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES)
            if e["type"] == "run.health" and e["data"]["run_id"] == run_id]


def system(request):
    assert [m["role"] for m in request["messages"]].count("system") == 1
    return request["messages"][0]["content"]


SHOWN = {"at": REPORT["at"], "findings": [FINDING], "unknown": [{"name": "saat", "reason": "süre yetmedi"}],
         "checks": [], "error": None}


def test_the_model_gets_the_report_and_the_phone_gets_the_findings_first(client, ctx, device, fake, doctor):
    fake.turns = [text_turn("Kart kapalı.")]
    conversation, ids, run = ask(client, device)
    assert run["state"] == "done" and run["health"] == SHOWN
    assert doctor.asked == [{"op": "report"}]
    request = fake.requests[-1]
    assert "SAĞLIK RAPORU" in system(request) and "wlp8s0 arayüzü kapalı." in system(request)
    assert TOOLS_RULE not in system(request)  # that one is about the phone
    assert [t["function"]["name"] for t in request["tools"]] == ["server_check", "server_service", "server_logs"]
    types = [e["type"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES)]
    assert types.index("run.health") < types.index("run.delta")
    page = client.get(f"/api/v1/conversations/{conversation['id']}", headers=device["headers"]).json()["messages"]
    assert page[0]["health"] is None and page[1]["health"] == SHOWN


def test_the_report_is_taken_before_the_model_is_loaded(client, ctx, device, fake, doctor):
    fake.turns, fake.states = [text_turn("Tamam.")], {"muse-fast": "unloaded"}
    _, ids, _ = ask(client, device)
    stages = [e["data"]["stage"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.status"]
    assert stages.index("reading") < stages.index("loading_model")


def test_a_tool_is_answered_by_the_doctor_without_a_proposal_and_with_the_gate_held(client, ctx, device, fake, doctor):
    fake.turns = [tool_turn(("c1", "server_check", '{"topic":"network"}')), text_turn("Sürücü hata veriyor.")]
    doctor.delay = 0.3
    conversation = new_conversation(client, device["headers"])
    ids = send(client, device["headers"], conversation["id"], text="Wi-Fi?", server=True).json()
    eventually(lambda: len(doctor.asked) == 2)
    assert ctx.runs.gate.busy_model == "muse-fast"
    run = wait_run(client, device["headers"], ids["run_id"])
    assert run["text_so_far"] == "Sürücü hata veriyor." and run["health"]["checks"] == ["ağ"]
    assert doctor.asked[1] == {"op": "tool", "name": "server.check", "arguments": {"topic": "network"}}
    assert proposal_rows(ctx, ids["run_id"]) == []
    reply = fake.requests[-1]["messages"][-1]
    assert reply["role"] == "tool" and reply["tool_call_id"] == "c1" and reply["name"] == "server_check"
    body = json.loads(reply["content"])
    assert body["status"] == "ok" and body["result"]["topic"] == "network" and "<|im_end|>" not in reply["content"]
    details = [e["data"]["detail"] for e in ctx.store.events_after(0, device_id=ALL_DEVICES) if e["type"] == "run.status" and e["data"]["stage"] == "reading"]
    assert details == ["Sunucu inceleniyor.", "Sunucu inceleniyor: ağ."]
    assert [h["checks"] for h in health_events(ctx, ids["run_id"])] == [[], ["ağ"]]


def test_the_raw_result_is_neither_stored_nor_sent(client, ctx, device, fake, doctor):
    fake.turns = [tool_turn(("c1", "server_check", '{"topic":"network"}')), text_turn("Tamam.")]
    _, ids, _ = ask(client, device)
    assert "ath12k" in json.dumps(fake.requests[-1], ensure_ascii=False)
    everything = "\n".join(ctx.store._conn.iterdump())
    assert "ath12k" not in everything


def test_what_the_doctor_refuses_goes_back_to_the_model_and_is_not_listed_as_looked_at(client, ctx, device, fake, doctor):
    doctor.results["server.check"] = {"error": "topic must be one of: cpu"}
    fake.turns = [tool_turn(("c1", "server_check", '{"topic":"wifi"}')), text_turn("Bilmiyorum.")]
    _, ids, run = ask(client, device)
    assert json.loads(fake.requests[-1]["messages"][-1]["content"]) == {"status": "failed", "error": "topic must be one of: cpu"}
    assert run["health"]["checks"] == []


def test_five_calls_and_then_an_answer_without_tools(client, ctx, device, fake, doctor):
    calls = [(f"c{n}", "server_logs", json.dumps({"level": "error", "hours": n + 1})) for n in range(6)]
    doctor.results["server.logs"] = {"groups": []}
    fake.turns = [tool_turn(*calls), text_turn("Bu kadar.")]
    _, ids, run = ask(client, device)
    assert run["state"] == "done" and len(doctor.asked) == 1 + 5
    last = fake.requests[-1]
    assert "tools" not in last and FINAL_TOOLS_RULE in system(last)
    assert json.loads(last["messages"][-1]["content"]) == {"status": "failed", "error": "limit"}


def test_without_a_doctor_the_answer_comes_and_says_so_for_good(client, ctx, device, fake):
    fake.turns = [text_turn("Sunucuya bakamadım.")]
    conversation, ids, run = ask(client, device)
    assert run["state"] == "done"
    assert run["health"] == {"at": None, "findings": [], "unknown": [], "checks": [], "error": "Doktor servisi çalışmıyor."}
    request = fake.requests[-1]
    assert "tools" not in request and "SAĞLIK RAPORU" not in system(request) and "Doktor servisi çalışmıyor." in system(request)


def test_a_doctor_that_dies_in_the_middle_is_told_to_the_model(client, ctx, device, fake, doctor):
    class Gone(dict):
        def get(self, *_):
            raise OSError("gone")  # the connection closes without an answer
    doctor.results = Gone()
    doctor.handle_error = lambda *_: None
    fake.turns = [tool_turn(("c1", "server_check", '{"topic":"network"}')), text_turn("Rapora göre kart kapalı.")]
    _, ids, run = ask(client, device)
    assert run["state"] == "done" and run["health"]["checks"] == [] and run["health"]["findings"] == [FINDING]
    assert json.loads(fake.requests[-1]["messages"][-1]["content"])["status"] == "failed"


def test_a_model_without_tools_answers_from_the_report(client, ctx, device, fake, doctor):
    fake.turns = [text_turn("Kart kapalı.")]
    _, ids, run = ask(client, device, model="qwen3.8-27b")
    assert run["health"] == SHOWN and "tools" not in fake.requests[-1]
    assert "SAĞLIK RAPORU" in system(fake.requests[-1]) and "araçları kullan" not in system(fake.requests[-1])


def test_the_answer_is_marked_and_never_reaches_a_later_search(client, ctx, device, fake, doctor):
    queries = []

    class Recorder(WebSearch):
        async def gather(self, text, history, model, on_stage):
            queries.append((text, [m["text"] for m in history]))
            return await super().gather(text, history, model, on_stage)

    ctx.runs._search = Recorder(FakeSearxng([hit(1)]), FakeReader(), ctx.runs._upstream, ctx.catalog.capabilities)
    fake.turns = [text_turn("wlp8s0 kapalı.")]
    conversation, ids, _ = ask(client, device, web=True)
    message = ctx.store.get_message(ids["assistant_message_id"])
    assert message["tainted"] and message["sensitive_origin"]
    assert queries == [("Wi-Fi neden çalışmıyor?", [])]  # the search ran before the report entered any prompt
    assert not [r for r in fake.requests[:-1] if "wlp8s0" in json.dumps(r)]
    fake.turns = [text_turn("Peki.")]
    ask(client, device, "ath12k sürücüsü nedir?", conversation, web=True, server=False, client_msg_id="msg-0002")
    assert all("wlp8s0" not in text for text in queries[1][1])


def test_phone_tools_ask_first_in_a_run_that_saw_the_server(client, ctx, device, fake, doctor):
    fake.turns = [tool_turn(("c1", "server_check", '{"topic":"network"}'), ("c2", "device_status", "{}")), text_turn("Tamam.")]
    with phone(client, ctx, device):
        conversation = new_conversation(client, device["headers"])
        ids = send(client, device["headers"], conversation["id"], text="İkisi de", server=True, tools=True).json()
        proposal = pending(ctx, ids["run_id"])
        assert (proposal["tool"], proposal["decision"], proposal["forced_ask"]) == ("device.status", "ask", True)
        assert ctx.runs.gate.busy_model is None  # the phone decides: the model is free for others, as always
        answer(client, device, ids["run_id"], proposal["id"], result={"battery_percent": 80})
        run = wait_run(client, device["headers"], ids["run_id"])
    assert run["state"] == "done" and run["health"]["checks"] == ["ağ"]
    assert TOOLS_RULE in system(fake.requests[0]) and len(fake.requests[0]["tools"]) == 4
    assert [json.loads(m["content"])["status"] for m in fake.requests[-1]["messages"] if m["role"] == "tool"] == ["ok", "ok"]


def test_a_phone_cannot_offer_the_servers_tools(client, ctx, device, fake, doctor):
    fake.turns = [tool_turn(("c1", "server_check", '{"topic":"network"}')), text_turn("Olmaz.")]
    offer = {"name": "server.check", "version": 1, "decision": "auto"}
    with phone(client, ctx, device, tools=(STATUS, offer)):
        _, ids, _ = ask(client, device, server=False, tools=True)
    assert [t["function"]["name"] for t in fake.requests[0]["tools"]] == ["device_status"]
    assert doctor.asked == [] and proposal_rows(ctx, ids["run_id"]) == []
    assert json.loads(fake.requests[-1]["messages"][-1]["content"]) == {"status": "failed", "error": "unknown_tool"}


def test_cancelling_while_the_doctor_measures(client, ctx, device, fake, doctor):
    doctor.delay = 2
    conversation = new_conversation(client, device["headers"])
    ids = send(client, device["headers"], conversation["id"], text="?", server=True).json()
    eventually(lambda: doctor.asked)
    assert client.post(f"/api/v1/runs/{ids['run_id']}/cancel", headers=device["headers"]).status_code == 200
    start = time.monotonic()
    assert wait_run(client, device["headers"], ids["run_id"])["state"] == "cancelled"
    assert time.monotonic() - start < 1 and fake.requests == []


def test_a_plain_message_has_no_health_and_no_doctor(client, ctx, device, fake, doctor):
    fake.turns = [text_turn("Merhaba.")]
    _, ids, run = ask(client, device, server=False)
    assert run["health"] is None and doctor.asked == [] and health_events(ctx, ids["run_id"]) == []


def test_the_fingerprint_changes_only_when_the_server_is_asked():
    plain = request_hash("c", "x", None, False, [])
    assert request_hash("c", "x", None, False, [], server=False) == plain != request_hash("c", "x", None, False, [], server=True)


def test_a_deleted_conversation_loses_its_findings(client, ctx, device, fake, doctor):
    fake.turns = [text_turn("Kart kapalı.")]
    conversation, ids, _ = ask(client, device)
    ctx.store.delete_conversation(conversation["id"])
    ctx.store.purge_deleted_conversations("9999")
    assert ctx.store.get_message(ids["assistant_message_id"])["health"] is None and health_events(ctx, ids["run_id"]) == []


def test_the_report_alone(client, device, doctor):
    response = client.get("/api/v1/server/health", headers=device["headers"])
    alone = {**SHOWN, "findings": [{**finding, "repair": None} for finding in SHOWN["findings"]]}
    assert response.status_code == 200 and response.json() == alone
    assert client.get("/api/v1/server/health").status_code == 401


def test_the_report_alone_without_a_doctor(client, device):
    response = client.get("/api/v1/server/health", headers=device["headers"])
    assert response.status_code == 503
    assert response.json()["error"] == {"code": "server_doctor_unavailable", "message": "Doktor servisi çalışmıyor."}


@pytest.mark.parametrize("name, arguments, words", [
    ("server.check", {"topic": "gpu"}, "ekran kartı"), ("server.check", {"topic": "x" * 200}, "x" * 59 + "…"),
    ("server.service", {"unit": "llama-swap.service"}, "llama-swap.service"),
    ("server.logs", {"level": "error", "hours": 24}, "günlük"),
    ("server.logs", {"level": "all", "hours": 3, "contains": "ath12k\nx", "unit": "a.service"}, "günlük (a.service, ath12k x)"),
    ("server.logs", {"level": "error", "hours": 3, "contains": 7}, "günlük"), ("server.check", {}, "sunucu"),
])
def test_what_was_looked_at_is_said_in_words(name, arguments, words):
    assert serverrun.describe(name, arguments) == words


def test_every_topic_of_the_doctor_has_a_name():
    from sisyphos_gateway.doctor.tools import TOPICS
    assert set(serverrun.TOPICS) == set(TOPICS)
