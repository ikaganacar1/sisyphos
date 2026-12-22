import json

import httpx
import pytest

from sisyphos_gateway.toolcalls import MAX_ARGUMENT_CHARS, MAX_CALLS, ToolCallAssembler, assistant_echo
from sisyphos_gateway.upstream import Upstream
from tests.fake_upstream import FakeUpstream
from tests.tool_streams import text_turn, tool_turn


def feed(chunks) -> tuple[ToolCallAssembler, str | None]:
    """Run the chunks through an assembler the way chat_stream does."""
    assembler, finish = ToolCallAssembler(), None
    for chunk in chunks:
        for choice in chunk.get("choices") or []:
            delta = choice.get("delta") or {}
            if delta.get("tool_calls"):
                assembler.add(choice.get("index", 0), delta["tool_calls"])
            finish = choice.get("finish_reason") or finish
    return assembler, finish


def test_one_call_with_chunked_arguments_is_assembled():
    assembler, finish = feed(tool_turn(("call_1", "calendar_list_events", '{"start": "2026-12-23"}'), split=5))
    [call] = assembler.calls(finish)
    assert (call.id, call.name, call.arguments, call.error) == (
        "call_1", "calendar_list_events", {"start": "2026-12-23"}, None)


def test_two_parallel_calls_are_kept_apart_by_index():
    assembler, finish = feed(tool_turn(("a", "calendar_list_events", '{"start": "x"}'), ("b", "device_status", "{}")))
    assert [(c.id, c.name, c.arguments) for c in assembler.calls(finish)] == [
        ("a", "calendar_list_events", {"start": "x"}), ("b", "device_status", {})]


def test_interleaved_argument_pieces_go_to_their_own_call():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "a", "function": {"name": "f", "arguments": '{"x"'}}])
    assembler.add(0, [{"index": 1, "id": "b", "function": {"name": "g", "arguments": '{"y"'}}])
    assembler.add(0, [{"index": 0, "function": {"arguments": ": 1}"}}, {"index": 1, "function": {"arguments": ": 2}"}}])
    assert [c.arguments for c in assembler.calls("tool_calls")] == [{"x": 1}, {"y": 2}]


def test_calls_of_another_choice_are_kept_apart():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "a", "function": {"name": "f", "arguments": "{}"}}])
    assembler.add(1, [{"index": 0, "id": "b", "function": {"name": "g", "arguments": "{}"}}])
    assert [c.id for c in assembler.calls("tool_calls")] == ["a"]
    assert [c.id for c in assembler.calls("tool_calls", choice_index=1)] == ["b"]


@pytest.mark.parametrize("raw, arguments, error", [
    ("", {}, None), ("  ", {}, None), ('{"a": [1, 2]}', {"a": [1, 2]}, None),
    ('{"a": 1', None, "invalid_json"), ("[1]", None, "not_an_object"), ('"x"', None, "not_an_object"),
])
def test_arguments_are_judged_only_at_the_end(raw, arguments, error):
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "a", "function": {"name": "f", "arguments": raw}}])
    [call] = assembler.calls("tool_calls")
    assert (call.arguments, call.error) == (arguments, error)


def test_a_length_finish_marks_every_call_truncated():
    assembler, _ = feed(tool_turn(("a", "f", "{}"), ("b", "g", '{"x": 1}')))
    assert {c.error for c in assembler.calls("length")} == {"truncated"}
    assert all(c.arguments is None for c in assembler.calls("length"))


def test_first_id_sticks_and_a_missing_id_is_generated():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "first", "function": {"name": "f"}}, {"index": 0, "id": "second"}])
    assembler.add(0, [{"index": 3, "function": {"name": "g", "arguments": "{}"}}])
    assert [c.id for c in assembler.calls("tool_calls")] == ["first", "call_3"]


def test_a_call_without_a_name_is_broken():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "a", "function": {"arguments": "{}"}}])
    assert assembler.calls("tool_calls")[0].error == "missing_name"


def test_overlong_arguments_are_broken_and_not_kept_growing():
    assembler = ToolCallAssembler()
    for _ in range(3):
        assembler.add(0, [{"index": 0, "id": "a", "function": {"name": "f", "arguments": "x" * MAX_ARGUMENT_CHARS}}])
    [call] = assembler.calls("tool_calls")
    assert call.error == "too_long" and len(call.raw_arguments) <= 2 * MAX_ARGUMENT_CHARS


def test_calls_beyond_the_cap_are_dropped():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": i, "id": f"c{i}", "function": {"name": "f", "arguments": "{}"}}
                      for i in range(MAX_CALLS + 4)])
    assert len(assembler.calls("tool_calls")) == MAX_CALLS


def test_malformed_deltas_are_ignored():
    assembler = ToolCallAssembler()
    assembler.add(0, "x")
    # None and 3 are skipped; the dict's string index counts as 0, its id and function are unusable
    assembler.add(0, [None, 3, {"index": "1", "id": 5, "function": "f"}])
    # a string choice index counts as 0: this fills the same (0, 0) call
    assembler.add("0", [{"index": 0, "id": "a", "function": {"name": "f", "arguments": "{}"}}])
    assert [(c.id, c.name, c.arguments) for c in assembler.calls("tool_calls")] == [("a", "f", {})]


def test_assistant_echo_keeps_ids_and_names_and_normalises_arguments():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "a", "function": {"name": "device_status", "arguments": '{ "x" : "ğ" }'}},
                      {"index": 1, "id": "b", "function": {"name": "broken", "arguments": "{"}}])
    echo = assistant_echo("Bakıyorum.", assembler.calls("tool_calls"))
    assert echo == {"role": "assistant", "content": "Bakıyorum.", "tool_calls": [
        {"id": "a", "type": "function", "function": {"name": "device_status", "arguments": '{"x":"ğ"}'}},
        {"id": "b", "type": "function", "function": {"name": "broken", "arguments": "{}"}}]}


@pytest.fixture
def fake():
    return FakeUpstream()


@pytest.fixture
async def upstream(fake):
    client = Upstream("http://upstream", transport=httpx.ASGITransport(app=fake.app))
    yield client
    await client.aclose()


@pytest.mark.anyio
async def test_chat_stream_feeds_the_assembler_and_yields_the_turn_text(upstream, fake):
    fake.turns = [tool_turn(("call_1", "device_status", "{}"), text="Bakıyorum.")]
    info, assembler = {}, ToolCallAssembler()
    text = "".join([piece async for piece in upstream.chat_stream({"model": "m", "messages": []}, info,
                                                                  tool_calls=assembler)])
    assert text == "Bakıyorum." and info["finish_reason"] == "tool_calls"
    assert [c.name for c in assembler.calls(info["finish_reason"])] == ["device_status"]


@pytest.mark.anyio
async def test_chat_stream_without_an_assembler_ignores_tool_calls(upstream, fake):
    fake.turns = [tool_turn(("call_1", "device_status", "{}"), text="x")]
    info = {}
    assert [p async for p in upstream.chat_stream({"model": "m", "messages": []}, info)] == ["x"]
    assert info["finish_reason"] == "tool_calls"


@pytest.mark.anyio
async def test_scripted_turns_are_served_in_order_then_the_plain_reply(upstream, fake):
    fake.turns = [text_turn("bir"), text_turn("iki")]
    for expected in ("bir", "iki", "Merhaba!"):
        assert "".join([p async for p in upstream.chat_stream({"model": "m", "messages": []}, {})]) == expected
    assert [json.loads(raw)["model"] for raw in fake.raw_requests] == ["m", "m", "m"]


def test_absurdly_deep_arguments_fail_as_invalid_json_not_with_an_exception():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "c1", "function": {"name": "device_status", "arguments": "[" * 10_000}}])
    [call] = assembler.calls("tool_calls")
    assert (call.arguments, call.error) == (None, "invalid_json")


def test_a_name_or_an_id_over_its_cap_fails_the_call_and_stops_growing():
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "c1", "function": {"name": "x" * 40}}])
    assembler.add(0, [{"index": 0, "function": {"name": "y" * 40}}])
    assembler.add(0, [{"index": 0, "function": {"name": "z" * 10_000}}])
    assembler.add(0, [{"index": 1, "id": "i" * 129, "function": {"name": "device_status", "arguments": "{}"}}])
    long_name, long_id = assembler.calls("tool_calls")
    assert (long_name.error, len(long_name.name), long_name.arguments) == ("invalid_name", 64, None)
    assert (long_id.error, long_id.id) == ("invalid_name", "call_1")
    ok = ToolCallAssembler()
    ok.add(0, [{"index": 0, "id": "i" * 128, "function": {"name": "n" * 64, "arguments": "{}"}}])
    assert ok.calls("tool_calls")[0].error is None


def test_arguments_that_are_not_valid_unicode_are_broken():
    """`"\\ud83d"` is valid JSON, but the value can neither be stored nor sent back to the model."""
    assembler = ToolCallAssembler()
    assembler.add(0, [{"index": 0, "id": "a", "function": {"name": "f", "arguments": '{"x": "\\ud83d"}'}}])
    assert assembler.calls("tool_calls")[0].error == "invalid_json"
