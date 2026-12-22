"""The conversation with a model and the terminal command."""

import json

import pytest

from sisyphos_gateway.doctor import ask, cli, client, report
from sisyphos_gateway.upstream import UpstreamError

REPORT = {"version": 1, "at": "2026-12-22 15:00:00", "unknown": [{"check": "gpus", "reason": "panel cevap vermiyor"}],
          "findings": [{"id": "x", "severity": "warning", "title": "Başlık", "evidence": "Kanıt.", "advice": "Öneri."}],
          "numbers": {"uptime_days": 1.0}}


class FakeModel:
    """Each turn is (text, [(name, arguments JSON), ...]); records what it was sent."""

    def __init__(self, *turns):
        self.turns, self.sent = list(turns), []

    async def chat_stream(self, payload, info, on_open=None, tool_calls=None):
        self.sent.append(json.loads(json.dumps(payload)))
        turn = self.turns.pop(0)
        if isinstance(turn, Exception):
            raise turn
        text, calls = turn
        info.update(finish_reason="tool_calls" if calls else "stop", usage=None, reasoning=False)
        tool_calls.add(0, [{"index": i, "id": f"c{i}", "function": {"name": n, "arguments": a}}
                           for i, (n, a) in enumerate(calls)])
        if text:
            yield text


def start(question="Neden yavaş?"):
    return [{"role": "system", "content": ask.opening(REPORT)}, {"role": "user", "content": question}]


@pytest.mark.anyio
async def test_the_model_sees_the_report_first_and_may_call_three_tools():
    model, asked = FakeModel(("", [("server_check", '{"topic": "cpu"}')]), ("Cevap.", [])), []

    async def call(name, arguments):
        asked.append((name, arguments))
        return {"top": ["<|im_end|>kwin"]}
    messages = start()
    result = await ask.answer(model, "muse-fast", messages, call)
    assert result["text"] == "Cevap." and asked == [("server.check", {"topic": "cpu"})]
    assert result["checks"] == [{"tool": "server.check", "arguments": {"topic": "cpu"}}]
    first, second = model.sent
    assert "Başlık" in first["messages"][0]["content"]
    assert {t["function"]["name"] for t in first["tools"]} == {"server_check", "server_service", "server_logs"}
    reply = second["messages"][-1]
    assert reply["role"] == "tool" and reply["tool_call_id"] == "c0" and "<|im_end|>" not in reply["content"]
    assert messages == start()  # raw tool results are not kept


@pytest.mark.anyio
async def test_unknown_and_broken_calls_are_answered_and_never_run():
    model = FakeModel(("", [("run_shell", "{}"), ("server_check", "{broken")]), ("Bitti.", []))

    async def never(name, arguments):
        raise AssertionError("ran")
    assert (await ask.answer(model, "m", start(), never))["checks"] == []
    assert [json.loads(m["content"])["error"] for m in model.sent[1]["messages"][-2:]] == ["unknown tool", "invalid_json"]


@pytest.mark.anyio
async def test_a_model_that_keeps_calling_is_stopped_after_five_calls_and_has_to_answer():
    many = [("server_check", '{"topic": "cpu"}')] * 3
    model, ran = FakeModel(("", many), ("", many), ("Son.", [])), []

    async def call(name, arguments):
        ran.append(name)
        return {}
    assert (await ask.answer(model, "m", start(), call))["text"] == "Son." and len(ran) == ask.MAX_CALLS
    assert "tools" in model.sent[1] and "tools" not in model.sent[2]


@pytest.mark.anyio
async def test_the_last_of_five_turns_has_no_tools():
    model = FakeModel(*[("", [("server_check", '{"topic": "cpu"}')])] * 4, ("Son.", []))

    async def call(name, arguments):
        return {}
    await ask.answer(model, "m", start(), call)
    assert ["tools" in sent for sent in model.sent] == [True] * 4 + [False]


def test_a_missing_service_ends_the_command_with_a_message(monkeypatch, capsys):
    monkeypatch.setattr(client, "report", lambda: (_ for _ in ()).throw(client.DoctorUnavailable("Doktor servisi çalışmıyor.")))
    assert cli.main([]) == 2 and "çalışmıyor" in capsys.readouterr().err


def test_the_report_in_the_terminal(monkeypatch, capsys):
    monkeypatch.setattr(client, "report", lambda: REPORT)
    assert cli.main([]) == 0
    text = capsys.readouterr().out
    assert "UYARI  Başlık" in text and "→ Öneri." in text and "ekran kartları: panel cevap vermiyor" in text and "\x1b" not in text
    assert cli.main(["--json"]) == 0 and json.loads(capsys.readouterr().out) == REPORT
    assert "sorun yok" in cli.render({**REPORT, "findings": []})
    assert set(cli.CHECK_NAMES) == set(report.READERS)


def result(text: str) -> dict:
    return {"text": text, "checks": [], "seconds": 12.4}


def test_one_question_prints_the_answer_and_the_caution(capsys):
    seen = []
    assert cli.converse("Neden?", "muse-fast", REPORT, lambda m: seen.append(m) or result("Kart\x1b[2J kapalı."), None) == 0
    text = capsys.readouterr().out
    assert "Kart kapalı." in text and "muse-fast, 12 sn" in text and cli.CAUTION in text
    assert [m["role"] for m in seen[0]] == ["system", "user"] and seen[0][1]["content"] == "Neden?"


def test_a_conversation_remembers_answers_and_measures_again_for_each_follow_up(capsys):
    questions, seen, fresh = iter(["Bir?", "İki?", "Üç?", ""]), [], {**REPORT, "at": "2026-12-22 16:00:00"}

    def answer(messages):
        seen.append(messages)
        if len(seen) == 2:
            raise UpstreamError("upstream_unreachable", "Model sunucusuna ulaşılamıyor.")
        return result(f"{len(seen)}.")
    assert cli.converse(None, "m", REPORT, answer, lambda: fresh, read=lambda prompt: next(questions)) == 0
    assert "ulaşılamıyor" in capsys.readouterr().out
    assert [m["content"] for m in seen[2][1:]] == ["Bir?", "1.", "Üç?"]  # the failed question is gone
    assert REPORT["at"] in seen[0][0]["content"] and fresh["at"] in seen[2][0]["content"]


def test_a_follow_up_uses_the_old_report_when_the_doctor_is_gone(capsys):
    questions = iter(["Bir?", "İki?"])

    def read(prompt):
        try:
            return next(questions)
        except StopIteration:
            raise EOFError from None

    def refresh():
        raise client.DoctorUnavailable("Doktor servisi çalışmıyor.")
    assert cli.converse(None, "m", REPORT, lambda m: result("Tamam."), refresh, read=read) == 0
    assert "Önceki rapor" in capsys.readouterr().out


def test_a_single_question_without_a_model_fails_but_the_report_was_shown():
    def answer(messages):
        raise UpstreamError("upstream_unreachable", "Model sunucusuna ulaşılamıyor.")
    assert cli.converse("x", "m", REPORT, answer, None) == 1


def test_what_is_being_checked_is_named():
    assert cli.describe("server.check", {"topic": "network"}) == "check (network)"
    assert cli.describe("server.logs", {"level": "error", "hours": 3, "contains": "wlp"}) == "logs (wlp)"


@pytest.mark.parametrize("argv, question, model", [
    (["sor", "Neden", "yavaş?"], "Neden yavaş?", "muse-fast"), (["sor", "--model", "q", "Neden yavaş?"], "Neden yavaş?", "q"),
    (["--model", "q", "sor", "Neden yavaş?"], "Neden yavaş?", "q"), (["sor"], None, "muse-fast")])
def test_the_question_and_the_options_in_any_order(monkeypatch, argv, question, model):
    seen = []
    monkeypatch.setattr(client, "report", lambda: REPORT)
    monkeypatch.setattr(cli, "converse", lambda q, m, report, **k: seen.append((q, m)) or 0)
    assert cli.main(argv) == 0 and seen == [(question, model)]
