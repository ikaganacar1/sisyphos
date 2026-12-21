"""Child-process text extractor for fetched pages (P2 E5).

Run as `python -I -m sisyphos_gateway.extract <html|pdf|text> <final_url>` with the body on stdin. It prints one JSON
line: `{"title", "text", "published"}`, or `{"error": "<code>"}` with exit status 1. The limits and the network lock
are applied before pypdf or trafilatura are imported, so a hostile document can neither exhaust the gateway nor
reach the network through a parser library. Nothing here imports httpx, and trafilatura's fetch helpers are never
called.
"""

import json
import os
import socket
import sys
import time

MAX_SOURCE_CHARS = 12_000
MAX_PDF_PAGES = 50
SELFTEST_ENV = "SISYPHOS_EXTRACT_SELFTEST"
KINDS = ("html", "pdf", "text")
SELFTEST_KINDS = ("selftest-network", "selftest-sleep")


def apply_limits() -> None:
    import resource
    resource.setrlimit(resource.RLIMIT_AS, (1536 * 1024 * 1024, 1536 * 1024 * 1024))
    resource.setrlimit(resource.RLIMIT_CPU, (10, 10))
    resource.setrlimit(resource.RLIMIT_NOFILE, (32, 32))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))


class _BlockedSocket(socket.socket):
    def __init__(self, *args, **kwargs):
        raise OSError("network disabled")


def _blocked(*args, **kwargs):
    raise OSError("network disabled")


def disable_network() -> None:
    socket.socket = _BlockedSocket
    socket.create_connection = _blocked
    socket.getaddrinfo = _blocked


def _clean(value) -> str | None:
    return value.strip()[:200] if isinstance(value, str) and value.strip() else None


def _pdf(body: bytes) -> dict:
    import io

    from pypdf import PdfReader
    reader = PdfReader(io.BytesIO(body))
    if reader.is_encrypted:
        raise ValueError("encrypted")
    text = "\n".join((page.extract_text() or "") for page in reader.pages[:MAX_PDF_PAGES])
    title = _clean(reader.metadata.title) if reader.metadata else None
    return {"title": title, "text": text, "published": None}


def _html(body: bytes, url: str) -> dict:
    import trafilatura
    text = trafilatura.extract(body, url=url, include_comments=False, include_tables=True,
                               favor_precision=True, output_format="txt")
    meta = trafilatura.extract_metadata(body, default_url=url)
    title = _clean(meta.title) if meta else None
    published = _clean(meta.date)[:10] if meta and _clean(meta.date) else None
    return {"title": title, "text": text or "", "published": published}


def _selftest(kind: str, argument: str) -> dict:
    if kind == "selftest-sleep":
        time.sleep(60)
        return {"title": None, "text": "slept", "published": None}
    try:
        socket.create_connection(("127.0.0.1", int(argument)), timeout=2).close()
    except OSError as exc:
        return {"title": None, "text": f"blocked: {exc}", "published": None}
    return {"title": None, "text": "connected", "published": None}


def run(kind: str, url: str, body: bytes) -> dict:
    if kind in SELFTEST_KINDS:
        if os.environ.get(SELFTEST_ENV) != "1":
            raise ValueError("selftest_disabled")
        return _selftest(kind, url)
    if kind == "pdf":
        result = _pdf(body)
    elif kind == "text":
        result = {"title": None, "text": body.decode("utf-8", errors="replace"), "published": None}
    elif kind == "html":
        result = _html(body, url)
    else:
        raise ValueError("bad_kind")
    result["text"] = result["text"].strip()[:MAX_SOURCE_CHARS]
    return result


def main(argv: list[str]) -> int:
    apply_limits()
    disable_network()
    try:
        if len(argv) != 2:
            raise ValueError("usage")
        body = sys.stdin.buffer.read()
        output = run(argv[0], argv[1], body)
    except MemoryError:
        output = {"error": "memory"}
    except Exception as exc:  # any parser failure is one error code, never a traceback with page content
        output = {"error": str(exc) if isinstance(exc, ValueError) and len(str(exc)) < 40 else "extract_failed"}
    sys.stdout.write(json.dumps(output, ensure_ascii=True) + "\n")
    sys.stdout.flush()
    return 1 if "error" in output else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
