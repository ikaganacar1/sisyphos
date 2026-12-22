"""SSE chunks of streamed turns, shaped like vLLM's (spec §8.1): a call's header chunk carries index, id and
name, then its arguments arrive in pieces."""


def _pieces(text: str, parts: int) -> list[str]:
    if not text:
        return []
    size = max(1, -(-len(text) // parts))
    return [text[i:i + size] for i in range(0, len(text), size)]


def tool_turn(*calls, text: str = "", split: int = 3, finish_reason: str = "tool_calls", choice: int = 0) -> list[dict]:
    """`calls` are (id, name, arguments_json) tuples; `text` is streamed first as conversational content."""
    chunks = [{"choices": [{"index": choice, "delta": {"content": piece}}]} for piece in _pieces(text, split)]
    for index, (call_id, name, arguments) in enumerate(calls):
        chunks.append({"choices": [{"index": choice, "delta": {"tool_calls": [
            {"index": index, "id": call_id, "type": "function", "function": {"name": name, "arguments": ""}}]}}]})
        for piece in _pieces(arguments, split):
            chunks.append({"choices": [{"index": choice, "delta": {"tool_calls": [
                {"index": index, "function": {"arguments": piece}}]}}]})
    chunks.append({"choices": [{"index": choice, "delta": {}, "finish_reason": finish_reason}]})
    chunks.append({"choices": [], "usage": {"prompt_tokens": 10, "completion_tokens": 5}})
    return chunks


def text_turn(text: str, split: int = 3) -> list[dict]:
    chunks = [{"choices": [{"index": 0, "delta": {"content": piece}}]} for piece in _pieces(text, split)]
    chunks.append({"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
    chunks.append({"choices": [], "usage": {"prompt_tokens": 10, "completion_tokens": 3}})
    return chunks
