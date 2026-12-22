"""The tool part of a run (spec §11.6, §11.7, plan P4a Task 6): what the model may call, the proposals it made, and
the futures the REST handler settles."""

import asyncio
import json
import re
from dataclasses import dataclass, field

from .device_tools import OfferedTool
from .prompt import FINAL_TOOLS_RULE, _SPECIAL_TOKEN, _neutralise
from .toolcalls import ToolCall
from .tools import REGISTRY, ToolSpec, by_wire, schemas, valid_arguments

MAX_MODEL_TURNS = 5
MAX_PROPOSALS = 5
REASON_CHARS = 300
WAITING_DETAIL = "Telefonda onay bekleniyor."
RUNNING_DETAIL = "Telefon aracı çalışıyor."
QUEUED_DETAIL = "Sırada bekliyor."
NO_TOOL_MODEL = "Bu model telefon araçlarını desteklemiyor; araçsız cevap verilecek."
NO_TOOLS_OFFERED = "Telefonda açık araç yok; araçsız cevap verilecek."
LIMIT_EMPTY = "Model araç sınırına ulaştı ve cevap yazmadı."

# Muse writes a call it may not make as text: `to=<name><|message|><atem:function_calls>…</atem:function_calls>`.
_MUSE_CALL_BLOCK = re.compile(r"<atem:function_calls\s*>.*?(?:</atem:function_calls\s*>|\Z)", re.DOTALL | re.IGNORECASE)
# Anywhere in the text, with the channel word that may come before it and the constrain marker that may sit in it.
_MUSE_HEADER = re.compile(r"(?:<\|channel\|>\s*\w+\s+)?to=[\w.\-]{1,64}(?:\s*<\|constrain\|>\s*\w+)?\s*<\|message\|>",
                          re.IGNORECASE)
# Qwen writes a call it may not make as `<tool_call>\n<function=name>…</function>\n</tool_call>`. Only a complete block
# with a `<function=` inside is a call; a bare `<tool_call>` is left to the special-token removal. The quantifiers are
# possessive and stop at the next `<tool_call>`: a model looping on an unclosed call must not cost more than linear
# time, because this runs on the event loop.
_QWEN_CALL_BLOCK = re.compile(r"<tool_call>(?:(?!</?tool_call>|<function=).)*+<function=(?:(?!</?tool_call>).)*+"
                              r"</tool_call>", re.DOTALL)
# Code is never touched: fenced blocks (an unclosed one runs to the end, as in Markdown) and inline code spans.
_FENCED_CODE = re.compile(r"^ {0,3}(?:`{3,}[^`\n]*\n.*?(?:^ {0,3}`{3,}[ \t]*$|\Z)"
                          r"|~{3,}[^\n]*\n.*?(?:^ {0,3}~{3,}[ \t]*$|\Z))", re.DOTALL | re.MULTILINE)
_INLINE_CODE = re.compile(r"(?<!`)(`+)(?!`)((?:(?!\n[ \t]*\n).)+?)(?<!`)\1(?!`)", re.DOTALL)


@dataclass(frozen=True)
class Outcome:
    status: str  # ok | denied | failed | unsupported | timeout | unavailable | cancelled
    result: object = None  # the cleaned, bounded result of ok / failed


class ToolBroker:
    """Futures of the proposals runs are waiting on. Only the event loop touches it, so settle and wake-up happen in
    one step with nothing in between."""

    def __init__(self) -> None:
        self._waiting: dict[str, asyncio.Future] = {}

    def register(self, proposal_id: str) -> asyncio.Future:
        future = asyncio.get_running_loop().create_future()
        self._waiting[proposal_id] = future
        return future

    def resolve(self, proposal_id: str, outcome: Outcome) -> None:
        future = self._waiting.get(proposal_id)
        if future is not None and not future.done():
            future.set_result(outcome)

    def discard(self, proposal_id: str) -> None:
        self._waiting.pop(proposal_id, None)


@dataclass
class ToolSession:
    """What one run may call (fixed at its start, T4) and its two separate budgets (§11.6)."""
    offered: dict  # protocol name -> OfferedTool, registry tools of the matching version only
    tools: list  # the OpenAI `tools` payload
    turns: int = 0
    proposals: int = 0
    seen: set = field(default_factory=set)

    @classmethod
    def open(cls, offered: dict, server: bool = False) -> "ToolSession | None":
        """`offered` is what the phone offers; `server` adds the doctor's tools, which no phone can offer."""
        # One allowed set, name AND version, so what the model sees and what may be proposed cannot differ.
        allowed = {name: tool for name, tool in offered.items() if name in REGISTRY
                   and REGISTRY[name].where == "phone" and tool.version == REGISTRY[name].version}
        if server:
            allowed.update({spec.name: OfferedTool(spec.name, spec.version, "auto")
                            for spec in REGISTRY.values() if spec.where == "server"})
        tools = schemas(allowed)
        if not tools:
            return None
        return cls(offered=allowed, tools=tools)

    def has(self, where: str) -> bool:
        return any(REGISTRY[name].where == where for name in self.offered)

    def without_server(self) -> "ToolSession | None":
        """The doctor turned out not to be there: only what the phone offers is left, if anything."""
        return ToolSession.open({name: tool for name, tool in self.offered.items() if REGISTRY[name].where == "phone"})

    def stays_here(self, calls: list[ToolCall]) -> bool:
        """The doctor can answer this turn alone: nobody has to decide anything, so the model gate is not given back."""
        specs = [by_wire(call.name) for call in calls]
        return self.has("server") and not any(spec is not None and spec.where == "phone" for spec in specs)

    def last_turn(self) -> bool:
        """The next model turn may not call: the last allowed turn, or any turn after the proposal budget (A1)."""
        return self.turns + 1 >= MAX_MODEL_TURNS or self.proposals >= MAX_PROPOSALS

    def payload(self) -> dict:
        """Extra keys of the next model turn. The last turn has no `tools` and no `tool_choice` key at all (A1)."""
        return {} if self.last_turn() else {"tools": self.tools, "tool_choice": "auto"}

    def check(self, call: ToolCall) -> tuple[ToolSpec | None, str | None]:
        """(spec, why it cannot be proposed). Broken, unknown and invalid calls never run (§11.7)."""
        if call.error is not None:
            return None, call.error
        spec = by_wire(call.name)
        if spec is None or spec.name not in self.offered:
            return None, "unknown_tool"
        # The doctor judges its own arguments and tells the model what is wrong with them.
        if spec.where == "phone" and not valid_arguments(spec.parameters, call.arguments):
            return spec, "invalid_arguments"
        if self.proposals >= MAX_PROPOSALS:
            return spec, "limit"
        if self._key(spec, call) in self.seen:
            return spec, "duplicate"  # the loop breaker of spec §5
        return spec, None

    def count(self, spec: ToolSpec, call: ToolCall) -> None:
        self.proposals += 1
        self.seen.add(self._key(spec, call))

    def decision(self, spec: ToolSpec, forced: bool) -> str:
        """auto | ask: what the phone is going to do, so the gateway waits long enough (§11.9)."""
        if forced or spec.risk == "critical" or self.offered[spec.name].decision == "ask":
            return "ask"
        return "auto"

    @staticmethod
    def _key(spec: ToolSpec, call: ToolCall) -> str:
        return spec.name + json.dumps(call.arguments, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def with_final_rule(messages: list[dict]) -> list[dict]:
    """The messages of the last turn: FINAL_TOOLS_RULE joins the first system message, never a second one (A1)."""
    first = messages[0]
    return [{**first, "content": first["content"] + "\n\n" + FINAL_TOOLS_RULE}, *messages[1:]]


def _json_object_end(text: str, start: int) -> int:
    """Index just past the balanced JSON object that begins at `start`, or len(text) when it is cut off."""
    depth, quoted, escaped = 0, False, False
    for index in range(start, len(text)):
        char = text[index]
        if quoted:
            escaped = not escaped and char == "\\"
            quoted = escaped or char != '"'
        elif char == '"':
            quoted = True
        elif char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return index + 1
    return len(text)


def _drop_headers(text: str) -> str:
    """Remove each Muse header, and the bare JSON object that follows it when there is no call-block wrapper."""
    parts, position = [], 0
    for match in _MUSE_HEADER.finditer(text):
        if match.start() < position:
            continue
        parts.append(text[position:match.start()])
        position = match.end()
        body = position
        while body < len(text) and text[body].isspace():
            body += 1
        if text.startswith("{", body):
            position = _json_object_end(text, body)
    parts.append(text[position:])
    return "".join(parts)


def _mask_code(text: str) -> tuple[str, str, list[str]]:
    """`text` with every code span replaced by a placeholder, the placeholder's sentinel and the spans."""
    spans: list[str] = []
    sentinel = next((chr(code) for code in range(0xE000, 0xF8FF) if chr(code) not in text), "\ue000")

    def hide(match: re.Match) -> str:
        spans.append(match.group())
        return f"{sentinel}{len(spans) - 1}{sentinel}"

    return _INLINE_CODE.sub(hide, _FENCED_CODE.sub(hide, text)), sentinel, spans


def _remove_special_tokens(text: str) -> str:
    """Repeatedly, so that removing one cannot assemble another."""
    while True:
        stripped = _SPECIAL_TOKEN.sub("", text)
        if stripped == text:
            return text
        text = stripped


def strip_tool_markup(text: str) -> str:
    """A model that was not allowed to call may still write its call as text. Remove it from the saved answer (A1).

    Only a leaked call goes: the Muse call block and header, a complete Qwen `<tool_call>` block, and leftover real
    special tokens. Other markup (`</video>`, `<s>`, `<function>`, ...) and everything in code stays as written; text
    without a leak comes back unchanged.
    """
    masked, sentinel, spans = _mask_code(text)
    cleaned = _remove_special_tokens(_QWEN_CALL_BLOCK.sub("", _drop_headers(_MUSE_CALL_BLOCK.sub("", masked))))
    while True:  # an inline span can hold a fenced block's placeholder: restore from the outside in
        restored = re.sub(f"{sentinel}(\\d+){sentinel}", lambda match: spans[int(match.group(1))], cleaned)
        if restored == cleaned:
            break
        cleaned = restored
    return cleaned.strip() if cleaned != text else text


def reason_from(text: str) -> str:
    return _neutralise(" ".join(text.split()))[:REASON_CHARS]


def proposal_view(proposal: dict, assistant_message_id: str) -> dict:
    """`tool.proposal` data and one `pending_proposals` item (spec §3, plus conversation_id, T5)."""
    return {"proposal_id": proposal["id"], "run_id": proposal["run_id"],
            "conversation_id": proposal["conversation_id"], "assistant_message_id": assistant_message_id,
            "tool": proposal["tool"], "args": proposal["args"], "risk": proposal["risk"],
            "reason": proposal["reason"], "expires_at": proposal["expires_at"], "forced_ask": proposal["forced_ask"]}


def model_content(outcome: Outcome | None, error: str | None = None) -> str:
    """The `content` of a role:tool message: always a JSON object (T17)."""
    if error is not None:
        body = {"status": "failed", "error": error}
    elif outcome.status == "ok":
        body = {"status": "ok", "result": outcome.result}
    elif outcome.status == "failed" and outcome.result is not None:
        detail = outcome.result
        body = {"status": "failed", "error": detail["error"] if isinstance(detail, dict) and "error" in detail
                else detail}
    else:
        body = {"status": outcome.status}
    return json.dumps(body, ensure_ascii=False, separators=(",", ":"))


def tool_message(call: ToolCall, content: str) -> dict:
    """Both the id and the name: the Muse template needs one of them to match the call (§11.7)."""
    return {"role": "tool", "tool_call_id": call.id, "name": call.name or "unknown", "content": content}
