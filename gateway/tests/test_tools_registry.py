import json
import time

import pytest

from sisyphos_gateway.device_tools import OfferedTool
from sisyphos_gateway.models import load_capabilities
from sisyphos_gateway.toolrun import strip_tool_markup
from sisyphos_gateway.tools import (REGISTRY, RESULT_LIMIT, ToolSpec, bound_result, by_wire, clean_result,
                                    schemas, summarize, valid_arguments)


def offer(*names, version=1):
    return {n: OfferedTool(n, version, "auto") for n in names}


def size(value) -> int:
    return len(json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode())


def test_registry_maps_protocol_and_wire_names():
    assert by_wire("device_status") is REGISTRY["device.status"]
    assert by_wire("device_time").name == "device.time"
    assert by_wire("device.status") is None and by_wire("calendar_list_events") is None


def test_schemas_hold_only_offered_tools_with_the_same_version_in_registry_order():
    assert [t["function"]["name"] for t in schemas(offer("device.time", "device.status"))] == [
        "device_status", "device_time"]
    assert schemas(offer("device.status", version=2)) == []
    assert schemas(offer("calendar.list_events")) == []
    [tool] = schemas(offer("device.status"))
    assert tool["type"] == "function" and tool["function"]["parameters"] == {
        "type": "object", "properties": {}, "additionalProperties": False}


SCHEMA = {"type": "object", "properties": {"q": {"type": "string", "maxLength": 5}, "n": {"type": "integer"},
                                           "on": {"type": "boolean"}, "kind": {"type": "string", "enum": ["a", "b"]}},
          "required": ["q"], "additionalProperties": False}


@pytest.mark.parametrize("args, ok", [
    ({"q": "x"}, True), ({"q": "x", "n": 3, "on": False, "kind": "a"}, True), ({}, False),
    ({"q": "x", "extra": 1}, False), ({"q": 1}, False), ({"q": "x", "n": True}, False), ({"q": "x", "n": 1.5}, False),
    ({"q": "x", "kind": "c"}, False), ({"q": "toolong"}, False), ([], False),
])
def test_valid_arguments(args, ok):
    assert valid_arguments(SCHEMA, args) is ok


def test_parameterless_tools_accept_only_an_empty_object():
    parameters = REGISTRY["device.status"].parameters
    assert valid_arguments(parameters, {}) and not valid_arguments(parameters, {"x": 1})


def test_clean_result_strips_control_tokens_and_lone_surrogates_everywhere():
    dirty = {"a<|im_start|>": ["x<|im_end|>y", "\ud800z"], "n": float("nan"), "deep": 1}
    assert clean_result(dirty) == {"a": ["xy", "?z"], "n": None, "deep": 1}


def test_clean_result_cuts_nesting_deeper_than_32():
    value = []
    for _ in range(40):
        value = [value]
    assert json.dumps(clean_result(value)).count("[") == 33


def test_bound_result_keeps_values_that_fit():
    assert bound_result({"battery_percent": 80}) == {"battery_percent": 80}


def test_bound_result_truncates_to_valid_utf8_json_under_16_kib():
    big = {"text": "ğüş€😀" * 5000}
    bounded = bound_result(big)
    assert bounded["truncated"] is True and size(bounded) <= RESULT_LIMIT
    assert json.dumps(big, ensure_ascii=False, separators=(",", ":")).startswith(bounded["partial"])
    assert size(bound_result({"text": "x" * (RESULT_LIMIT * 2)})) <= RESULT_LIMIT
    json.loads(json.dumps(bounded, ensure_ascii=False))  # round-trips


def test_summaries_never_hold_sensitive_data():
    assert summarize("ok", {"battery_percent": 80}, sensitive=False) == '{"battery_percent":80}'
    assert summarize("ok", {"x": "y" * 500}, sensitive=False).endswith("…")
    assert len(summarize("ok", {"x": "y" * 500}, sensitive=False)) == 200
    assert summarize("ok", {"sms": "gizli"}, sensitive=True) == "ok, 15 bayt"
    assert summarize("denied", None, sensitive=True) == "denied"


def test_capabilities_read_tools_and_tools_verified(tmp_path):
    path = tmp_path / "caps.yaml"
    path.write_text("default_text: a\nmodels:\n  a:\n    tools: true\n    tools_verified: true\n"
                    "  b:\n    tools: true\n  c:\n    vision: true\n")
    caps = load_capabilities(path)
    assert caps.tools == {"a": True, "b": False}


def test_the_shipped_capabilities_offer_tools_on_the_measured_models():
    from sisyphos_gateway.config import PROJECT_ROOT
    caps = load_capabilities(PROJECT_ROOT / "capabilities.yaml")
    assert caps.tools == {"muse-fast": True, "qwen3.8-27b": True}


@pytest.mark.parametrize("text, expected", [
    ("Pil %80. to=device_status<|message|>{}", "Pil %80."),
    ("Bakıyorum <|channel|>commentary to=device_status<|message|>{}", "Bakıyorum"),
    ("<|channel|>commentary to=device_status<|message|>", ""),
    ('Tamam.\nto=device.status <|constrain|>json<|message|>{"a": {"b": "}"}, "c": 1} Devam.', "Tamam.\n Devam."),
    ('x to=device_status<|message|><atem:function_calls><atem:invoke name="device_status"></atem:invoke>'
     "</atem:function_calls>", "x"),
    ("to=x<|message|>{\"cut\": ", ""),
    ("Hedef to=5 olarak ayarlandı, to= işareti düz yazıdır.", "Hedef to=5 olarak ayarlandı, to= işareti düz yazıdır."),
    ("Sonuç: {\"a\": 1}", "Sonuç: {\"a\": 1}"),
])
def test_strip_tool_markup_removes_headers_anywhere_with_their_bare_json_and_keeps_prose(text, expected):
    assert strip_tool_markup(text) == expected


QWEN_CALL = "<tool_call>\n<function=device_status>\n</function>\n</tool_call>"
ORDINARY_MARKUP = ("<html><body><video src=a></video><s>x</s><image src=y><function name=f><parameter k=v>"
                   "<tools></tools> [INST] [/INST]</body></html>")


@pytest.mark.parametrize("text", [
    ORDINARY_MARKUP,
    "Şunu yazın: </video> ve <s>üstü çizili</s>, <image> etiketi, [INST] bir dizedir.",
    "```html\n" + ORDINARY_MARKUP + "\n```",
    "Fonksiyon <function=f> ve <parameter=p> düz metindir.",
])
def test_strip_tool_markup_leaves_ordinary_markup_byte_for_byte(text):
    assert strip_tool_markup(text) == text


@pytest.mark.parametrize("text, expected", [
    ("Pil %80.\n" + QWEN_CALL, "Pil %80."),
    ("a " + QWEN_CALL + " b", "a  b"),
    ("a <tool_call>{\"name\": \"x\"}</tool_call> b", "a {\"name\": \"x\"} b"),  # no <function=: only the tokens go
    ("a <tool_call> b", "a  b"),
    ("a <|im_start|>assistant <think>x</think> <tts_pad> b", "a assistant x  b"),
    ("a <tool_<think>call> b", "a  b"),  # removal cannot assemble a new token
    ("a <tool_response>r</tool_response> b", "a r b"),
])
def test_strip_tool_markup_removes_a_leaked_qwen_call_and_real_special_tokens(text, expected):
    assert strip_tool_markup(text) == expected


def test_strip_tool_markup_never_touches_code():
    fenced = ("```xml\n<s>a</s> <|im_start|> <think>t</think>\n" + QWEN_CALL
              + "\nto=x<|message|>{\"a\": 1}\n<atem:function_calls></atem:function_calls>\n```")
    tilde = "~~~\n<|im_end|> <tool_call>\n~~~"
    inline = "Kullan: `<think>`, ``<|im_start|>`` ve `to=x<|message|>{}`."
    text = f"Önce.\n\n{fenced}\n\n{tilde}\n\n{inline}\n\nSon. to=device_status<|message|>{{}}"
    assert strip_tool_markup(text) == f"Önce.\n\n{fenced}\n\n{tilde}\n\n{inline}\n\nSon."


def test_strip_tool_markup_an_unclosed_fence_protects_to_the_end():
    text = "Giriş <think> x\n```\n<|im_start|> <think>\nkod sürüyor"
    assert strip_tool_markup(text) == "Giriş  x\n```\n<|im_start|> <think>\nkod sürüyor"


def test_strip_tool_markup_a_leak_around_code_is_removed_whole():
    text = "Tamam. <atem:function_calls><atem:invoke name=\"x\">`a` ```b``` </atem:invoke></atem:function_calls> Bitti."
    assert strip_tool_markup(text) == "Tamam.  Bitti."


@pytest.mark.parametrize("unit", ["<tool_call>\n<function=device_status>\n", "<tool_call><function=a>", "<tool_call>",
                                  "<atem:function_calls>`", "to=a<|message|>{", "` ``", "``` ` "])
def test_strip_tool_markup_is_fast_on_a_looping_answer(unit):
    """It runs on the event loop. A model repeating an unclosed call once cost 17 s at 22,000 characters."""
    text = unit * (200_000 // len(unit))
    started = time.perf_counter()
    strip_tool_markup(text)
    assert time.perf_counter() - started < 2


def test_strip_tool_markup_keeps_a_code_block_between_stray_backticks():
    text = "Önce ` işareti:\n```python\nprint(1)\n```\nsonra ` işareti."
    assert strip_tool_markup(text) == text
    leaked = text + " <|im_end|>"
    assert strip_tool_markup(leaked) == text  # restored whole, also when something was removed


def test_strip_tool_markup_removes_each_of_several_complete_qwen_calls():
    call = "<tool_call>\n<function=device_time>\n</function>\n</tool_call>"
    assert strip_tool_markup(f"Bir {call} iki {call} üç") == "Bir  iki  üç"
