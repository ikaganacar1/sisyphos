"""Child-process text extractor for fetched pages (P2 E5).

Run as `python -I -m sisyphos_gateway.extract <html|pdf|text> <final_url>` with the body on stdin. It prints one JSON
line: `{"title", "text", "published"}`, or `{"error": "<code>"}` with exit status 1. The kind `upload_pdf` reads a PDF
the owner uploaded (uploads.py): the same sandbox with its own limits, and `pages`, `truncated` and `no_text` in the
result. The limits and the network lock
are applied before pypdf or trafilatura are imported, so a hostile document can neither exhaust the gateway nor
reach the network through a parser library. Nothing here imports httpx, and trafilatura's fetch helpers are never
called.

Network denial has two layers. The real one, on x86_64 Linux, is a seccomp-BPF filter that makes `socket`,
`socketpair` and `io_uring_setup` fail with EPERM (and kills the process on any other architecture or x32 ABI), so
not even C code or `_socket.socket` can open a socket. The second layer is a Python-level patch of the `socket`
module, which is all there is on other architectures (the filter is skipped there) and stays as defence in depth.
If the filter cannot be installed on x86_64 the child exits with `sandbox_failed` (fail closed).
"""

import json
import os
import platform
import socket
import sys
import time

MAX_SOURCE_CHARS = 12_000
MAX_PDF_PAGES = 50
KIND_UPLOAD_PDF = "upload_pdf"  # a PDF the owner uploaded: upload limits and result, not the web page's (G4)
UPLOAD_MAX_PAGES = 300
UPLOAD_MAX_CHARS = 40_000
UPLOAD_SOFT_SECONDS = 15.0  # checked between pages; what was read by then is returned, marked truncated
UPLOAD_CPU_SECONDS = 22  # a little above the soft limit; the parent's own timeout is about the same
WEB_CPU_SECONDS = 10
SELFTEST_ENV = "SISYPHOS_EXTRACT_SELFTEST"
KINDS = ("html", "pdf", "text")
SELFTEST_KINDS = ("selftest-network", "selftest-sleep", "selftest-seccomp", "selftest-flood")

# seccomp (linux/seccomp.h, linux/filter.h, linux/audit.h); the filter is for x86_64 only.
PR_SET_NO_NEW_PRIVS = 38
PR_SET_SECCOMP = 22
SECCOMP_MODE_FILTER = 2
AUDIT_ARCH_X86_64 = 0xC000003E
SECCOMP_RET_KILL_PROCESS = 0x80000000
SECCOMP_RET_ERRNO = 0x00050000
SECCOMP_RET_ALLOW = 0x7FFF0000
EPERM = 1
X32_SYSCALL_BIT = 0x40000000
SYS_SOCKET, SYS_SOCKETPAIR, SYS_IO_URING_SETUP = 41, 53, 425
SYS_PTRACE, SYS_PROCESS_VM_READV, SYS_PROCESS_VM_WRITEV, SYS_PIDFD_GETFD = 101, 310, 311, 438
# No new sockets of any family, and no way to borrow or reach into another process (the gateway's own sockets).
DENIED_SYSCALLS = (SYS_SOCKET, SYS_SOCKETPAIR, SYS_IO_URING_SETUP,
                   SYS_PTRACE, SYS_PROCESS_VM_READV, SYS_PROCESS_VM_WRITEV, SYS_PIDFD_GETFD)
BPF_LD_W_ABS = 0x20   # BPF_LD | BPF_W | BPF_ABS
BPF_JEQ_K = 0x15      # BPF_JMP | BPF_JEQ | BPF_K
BPF_JGE_K = 0x35      # BPF_JMP | BPF_JGE | BPF_K
BPF_RET_K = 0x06      # BPF_RET | BPF_K
SECCOMP_DATA_NR = 0   # struct seccomp_data { int nr; __u32 arch; ... }
SECCOMP_DATA_ARCH = 4


def cpu_limit(kind: str) -> int:
    return UPLOAD_CPU_SECONDS if kind == KIND_UPLOAD_PDF else WEB_CPU_SECONDS


def apply_limits(kind: str = "") -> None:
    import resource
    resource.setrlimit(resource.RLIMIT_AS, (1536 * 1024 * 1024, 1536 * 1024 * 1024))
    resource.setrlimit(resource.RLIMIT_CPU, (cpu_limit(kind), cpu_limit(kind)))
    resource.setrlimit(resource.RLIMIT_NOFILE, (32, 32))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))


def seccomp_program() -> list[tuple[int, int, int, int]]:
    """The BPF program as (code, jt, jf, k) tuples; jump offsets count instructions after the jumping one."""
    deny = SECCOMP_RET_ERRNO | EPERM
    checks = [(BPF_JGE_K, X32_SYSCALL_BIT)] + [(BPF_JEQ_K, nr) for nr in DENIED_SYSCALLS]  # x32 ABI numbers: deny
    program = [
        (BPF_LD_W_ABS, 0, 0, SECCOMP_DATA_ARCH),
        (BPF_JEQ_K, 1, 0, AUDIT_ARCH_X86_64),          # right architecture: skip the kill
        (BPF_RET_K, 0, 0, SECCOMP_RET_KILL_PROCESS),
        (BPF_LD_W_ABS, 0, 0, SECCOMP_DATA_NR),
    ]
    # A match jumps over the checks after it and the allow, onto the deny (computed, so a new entry cannot skew it).
    program += [(code, len(checks) - i, 0, k) for i, (code, k) in enumerate(checks)]
    program += [(BPF_RET_K, 0, 0, SECCOMP_RET_ALLOW), (BPF_RET_K, 0, 0, deny)]
    return program


def install_seccomp() -> bool:
    """Install the network-denial filter. Returns False when skipped (not x86_64); raises OSError on failure."""
    if platform.machine() != "x86_64":
        return False
    import ctypes

    class SockFilter(ctypes.Structure):  # struct sock_filter
        _fields_ = [("code", ctypes.c_uint16), ("jt", ctypes.c_uint8), ("jf", ctypes.c_uint8),
                    ("k", ctypes.c_uint32)]

    class SockFprog(ctypes.Structure):  # struct sock_fprog
        _fields_ = [("len", ctypes.c_uint16), ("filter", ctypes.POINTER(SockFilter))]

    program = seccomp_program()
    filters = (SockFilter * len(program))(*(SockFilter(*item) for item in program))
    fprog = SockFprog(len(program), ctypes.cast(filters, ctypes.POINTER(SockFilter)))
    libc = ctypes.CDLL(None, use_errno=True)
    libc.prctl.restype = ctypes.c_int
    no_args = [ctypes.c_ulong(0)] * 3
    if libc.prctl(ctypes.c_int(PR_SET_NO_NEW_PRIVS), ctypes.c_ulong(1), *no_args) != 0:
        raise OSError(ctypes.get_errno(), "PR_SET_NO_NEW_PRIVS failed")
    if libc.prctl(ctypes.c_int(PR_SET_SECCOMP), ctypes.c_ulong(SECCOMP_MODE_FILTER),
                  ctypes.c_void_p(ctypes.addressof(fprog)), ctypes.c_ulong(0), ctypes.c_ulong(0)) != 0:
        raise OSError(ctypes.get_errno(), "PR_SET_SECCOMP failed")
    return True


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


def read_upload_pdf(reader, clock=time.monotonic) -> dict:
    """The text of an uploaded PDF as uploads.process reports it: at most UPLOAD_MAX_PAGES pages and UPLOAD_MAX_CHARS
    characters, `pages` is the total. Past UPLOAD_SOFT_SECONDS no further page is started."""
    total = len(reader.pages)
    deadline = clock() + UPLOAD_SOFT_SECONDS
    parts, length, read = [], 0, 0
    for page in reader.pages:
        if read >= UPLOAD_MAX_PAGES or length >= UPLOAD_MAX_CHARS or clock() > deadline:
            break
        read += 1
        piece = (page.extract_text() or "").strip()
        if piece:
            parts.append(piece)
            length += len(piece) + 2
    joined = "\n\n".join(parts)
    text = joined[:UPLOAD_MAX_CHARS]
    return {"title": None, "published": None, "pages": total, "text": text,
            "truncated": read < total or len(joined) > UPLOAD_MAX_CHARS, "no_text": not text}


def _upload_pdf(body: bytes) -> dict:
    import io

    from pypdf import PdfReader
    reader = PdfReader(io.BytesIO(body))
    if reader.is_encrypted and not reader.decrypt(""):
        raise ValueError("encrypted_pdf")
    return read_upload_pdf(reader)


def _html(body: bytes, url: str) -> dict:
    import trafilatura
    text = trafilatura.extract(body, url=url, include_comments=False, include_tables=True,
                               favor_precision=True, output_format="txt")
    meta = trafilatura.extract_metadata(body, default_url=url)
    title = _clean(meta.title) if meta else None
    published = _clean(meta.date)[:10] if meta and _clean(meta.date) else None
    return {"title": title, "text": text or "", "published": published}


def _selftest(kind: str, argument: str) -> dict:
    if kind == "selftest-flood":  # writes without end and never exits: the parent must cut it off and reap us
        chunk = b"x" * 65536
        while True:
            sys.stdout.buffer.write(chunk)
            sys.stdout.buffer.flush()
    if kind == "selftest-seccomp":  # the C-level socket calls, which the Python patch does not cover
        import _socket
        parts = []
        for name, call in (("socket", lambda: _socket.socket(_socket.AF_INET, _socket.SOCK_STREAM)),
                           ("socketpair", lambda: _socket.socketpair())):
            try:
                opened = call()
            except OSError as exc:
                parts.append(f"{name}=errno{exc.errno}")
            else:
                parts.append(f"{name}=open")
                if name == "socket":
                    try:
                        opened.settimeout(2)
                        opened.connect(("127.0.0.1", int(argument)))
                        parts.append("connected")
                    except OSError:
                        pass
        import ctypes
        libc = ctypes.CDLL(None, use_errno=True)
        # process_vm_readv on itself with no buffers: 0 when allowed, -1 with EPERM under the filter
        result = libc.syscall(SYS_PROCESS_VM_READV, os.getpid(), None, 0, None, 0, 0)
        parts.append(f"process_vm=errno{ctypes.get_errno()}" if result == -1 else "process_vm=open")
        with open("/proc/self/status") as status:
            mode = next((line.split()[1] for line in status if line.startswith("Seccomp:")), "?")
        return {"title": None, "text": " ".join(parts) + f" seccomp={mode}", "published": None}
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
    if kind == KIND_UPLOAD_PDF:
        return _upload_pdf(body)  # its own limits: neither MAX_SOURCE_CHARS nor the web page's page count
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
    try:
        apply_limits(argv[0] if argv else "")
        install_seccomp()
    except Exception:  # fail closed: without the sandbox no page is parsed
        sys.stdout.write(json.dumps({"error": "sandbox_failed"}) + "\n")
        sys.stdout.flush()
        return 1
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
