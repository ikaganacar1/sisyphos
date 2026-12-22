"""One request on a socket-activated connection (sisyphos-doctor@.service): one JSON line in, one JSON line out."""

import json
import logging
import sys

from . import report, tools

MAX_REQUEST = 8 * 1024


def handle(line: bytes) -> dict:
    if len(line) > MAX_REQUEST:
        return {"error": "request too large"}
    try:
        request = json.loads(line)
    except (ValueError, RecursionError):
        return {"error": "invalid JSON"}
    if not isinstance(request, dict):
        return {"error": "invalid request"}
    if request.get("op") == "report":
        return report.build()
    if request.get("op") == "tool":
        return tools.call(request.get("name"), request.get("arguments"))
    return {"error": "unknown operation"}


def main() -> None:
    logging.basicConfig(stream=sys.stderr, level=logging.INFO)  # stderr is the journal, stdout is the connection
    answer = handle(sys.stdin.buffer.readline(MAX_REQUEST + 1))
    sys.stdout.buffer.write(json.dumps(answer, ensure_ascii=False).encode() + b"\n")
    sys.stdout.buffer.flush()


if __name__ == "__main__":
    main()
