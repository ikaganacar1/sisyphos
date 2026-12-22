"""Assemble streamed tool calls into whole calls (spec §11.7, plan P4a Task 3).

vLLM streams a call as deltas: the first carries `index`, `id`, `type` and `function.name`, the rest carry pieces
of `function.arguments` (spec §8.1). Calls are keyed by (choice index, call index). Id, name and arguments are
collected apart and judged only after the stream ended, so nothing is ever proposed from half a JSON document.
"""

import json
from dataclasses import dataclass

MAX_CALLS = 16  # per turn; more is a degenerate stream, the rest is dropped
MAX_ARGUMENT_CHARS = 16_384
MAX_NAME_CHARS = 64
MAX_ID_CHARS = 128


@dataclass(frozen=True)
class ToolCall:
    id: str
    name: str  # the function name the model used, e.g. "device_status"
    raw_arguments: str
    arguments: dict | None  # None when the call is broken
    error: str | None = None  # truncated | missing_name | invalid_name | too_long | invalid_json | not_an_object


class ToolCallAssembler:
    def __init__(self) -> None:
        self._parts: dict[tuple[int, int], dict] = {}

    def add(self, choice_index, deltas) -> None:
        """Take the `delta.tool_calls` list of one streamed choice."""
        choice_index = choice_index if type(choice_index) is int else 0
        if not isinstance(deltas, list):
            return
        for delta in deltas:
            if not isinstance(delta, dict):
                continue
            index = delta.get("index", 0)
            key = (choice_index, index if type(index) is int else 0)
            part = self._parts.get(key)
            if part is None:
                if len(self._parts) >= MAX_CALLS:
                    continue
                part = self._parts[key] = {"id": "", "name": "", "arguments": "", "overflow": False}
            call_id = delta.get("id")
            if isinstance(call_id, str) and call_id and not part["id"]:
                if len(call_id) > MAX_ID_CHARS:
                    part["overflow"] = True  # a degenerate id: the call fails and the id is not kept
                else:
                    part["id"] = call_id
            function = delta.get("function")
            if not isinstance(function, dict):
                continue
            if isinstance(function.get("name"), str) and not part["overflow"]:
                part["name"] += function["name"]
                if len(part["name"]) > MAX_NAME_CHARS:  # stops growing: the call fails
                    part["name"], part["overflow"] = part["name"][:MAX_NAME_CHARS], True
            if isinstance(function.get("arguments"), str) and len(part["arguments"]) <= MAX_ARGUMENT_CHARS:
                part["arguments"] += function["arguments"]

    def calls(self, finish_reason: str | None, choice_index: int = 0) -> list[ToolCall]:
        """The calls of one choice in index order, judged now that the stream is over."""
        return [_judge(part, index, finish_reason)
                for (choice, index), part in sorted(self._parts.items()) if choice == choice_index]


def _judge(part: dict, index: int, finish_reason: str | None) -> ToolCall:
    call_id, name, raw = part["id"] or f"call_{index}", part["name"], part["arguments"]

    def broken(error: str) -> ToolCall:
        return ToolCall(call_id, name, raw, None, error)

    if finish_reason == "length":
        return broken("truncated")  # the token limit cut the turn: no call of it may run
    if part["overflow"]:
        return broken("invalid_name")
    if not name:
        return broken("missing_name")
    if len(raw) > MAX_ARGUMENT_CHARS:
        return broken("too_long")
    if not raw.strip():
        return ToolCall(call_id, name, raw, {})
    try:
        value = json.loads(raw)
        json.dumps(value, ensure_ascii=False).encode()  # a lone surrogate can be neither stored nor sent back
    except (ValueError, RecursionError):  # RecursionError: absurdly deep nesting
        return broken("invalid_json")
    if not isinstance(value, dict):
        return broken("not_an_object")
    return ToolCall(call_id, name, raw, value)


def assistant_echo(text: str, calls: list[ToolCall]) -> dict:
    """The assistant message that comes before the tool results in the next request (OpenAI format).

    Ids and names stay exactly as the model sent them: the Muse template matches a result to its call by id or
    name (spec §11.7). Arguments are sent back compact; a broken call is echoed as "{}" so the request stays valid.
    """
    return {"role": "assistant", "content": text, "tool_calls": [
        {"id": call.id, "type": "function", "function": {
            "name": call.name or "unknown",
            "arguments": json.dumps(call.arguments, ensure_ascii=False, separators=(",", ":"))
            if call.arguments is not None else "{}"}}
        for call in calls]}
