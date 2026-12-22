import asyncio
import gzip
import ipaddress
import platform
import socket
import threading
import time
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import httpcore
import pytest

from sisyphos_gateway import reader
from sisyphos_gateway import extract as extract_module
from sisyphos_gateway.reader import GuardedBackend, PolicyError, Reader, ReadError, public_address

pytestmark = pytest.mark.anyio

LOOPBACK = ipaddress.ip_address("127.0.0.1")
ALLOW_ALL = lambda address: True  # noqa: E731

ARTICLE_PARAGRAPHS = [
    "The harbour authority published its annual review of freight movements on Tuesday, noting that container "
    "volumes rose for the third year running while bulk cargo declined slightly.",
    "Officials attributed the growth to the new rail link, which cut the average transfer time between the quay "
    "and the inland depots from nine hours to just under four.",
    "Critics argued that the figures hide a widening gap between the largest shipping lines and the small "
    "operators, who say berth fees now take a larger share of every voyage.",
    "The review also lists planned dredging work for next spring, which is expected to allow vessels with a "
    "deeper draught to dock without waiting for the high tide.",
    "A public consultation on the proposals opens next month, and written comments will be accepted until the "
    "end of the quarter before the board votes on the final plan.",
]
ARTICLE = ("<html><head><title>Harbour review shows record freight</title>"
           '<meta property="article:published_time" content="2026-11-03T08:00:00Z"></head><body>'
           "<header><nav><a href='/'>Home</a> <a href='/about'>About</a> <a href='/jobs'>NAVJUNK</a></nav></header>"
           "<main><article><h1>Harbour review shows record freight</h1>"
           + "".join(f"<p>{p}</p>" for p in ARTICLE_PARAGRAPHS)
           + "</article></main><footer>FOOTERJUNK copyright cookie settings privacy</footer></body></html>")


def make_pdf(text_lines: list[str], title: str) -> bytes:
    stream = "BT /F1 12 Tf 14 TL 50 700 Td " + " T* ".join(f"({line}) Tj" for line in text_lines) + " ET"
    objects = [
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R "
        "/Resources << /Font << /F1 5 0 R >> >> >>",
        f"<< /Length {len(stream)} >>\nstream\n{stream}\nendstream",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        f"<< /Title ({title}) >>",
    ]
    out = b"%PDF-1.4\n"
    offsets = []
    for number, body in enumerate(objects, 1):
        offsets.append(len(out))
        out += f"{number} 0 obj\n{body}\nendobj\n".encode()
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode()
    out += b"".join(f"{offset:010d} 00000 n \n".encode() for offset in offsets)
    out += f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R /Info 6 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    return out


class Site:
    """A local test server. `routes` maps a path to (status, headers, body) or a callable(handler)."""

    def __init__(self):
        self.routes = {}
        self.connections = 0
        self.requests = []
        site = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                site.requests.append(self.path)
                route = site.routes.get(self.path)
                if route is None:
                    route = (404, {}, b"")
                if callable(route):
                    return route(self)
                status, headers, body = route
                self.send_response(status)
                for name, value in headers.items():
                    self.send_header(name, value)
                if "Content-Length" not in headers:
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        class Server(ThreadingHTTPServer):
            daemon_threads = True

            def get_request(self):
                result = super().get_request()
                site.connections += 1
                return result

            def handle_error(self, request, client_address):
                pass

        self.server = Server(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def url(self, path: str = "/") -> str:
        return f"http://127.0.0.1:{self.port}{path}"

    def html(self, path: str, body: str = ARTICLE, **headers):
        self.routes[path] = (200, {"Content-Type": "text/html; charset=utf-8", **headers}, body.encode())

    def close(self):
        self.server.shutdown()
        self.server.server_close()


@pytest.fixture
def site():
    server = Site()
    yield server
    server.close()


def open_reader(site: Site, **kwargs) -> Reader:
    return Reader(allow=kwargs.pop("allow", ALLOW_ALL), ports={site.port}, **kwargs)


async def read(site: Site, path: str, **kwargs):
    client = open_reader(site, **kwargs)
    try:
        return await client.read(site.url(path))
    finally:
        await client.aclose()


# 1. address policy

@pytest.mark.parametrize("text", [
    "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "100.64.0.1", "169.254.169.254", "::1", "fe80::1",
    "fd00::1", "224.0.0.1", "239.255.255.250", "ff02::1", "ff0e::1", "::ffff:127.0.0.1", "0.0.0.0", "240.0.0.1",
    "2002:7f00:1::", "2001::1", "64:ff9b::7f00:1", "fec0::1"])
def test_non_public_addresses_are_refused(text):
    assert public_address(ipaddress.ip_address(text)) is False


@pytest.mark.parametrize("text", ["1.1.1.1", "8.8.8.8", "2606:4700:4700::1111"])
def test_public_addresses_are_allowed(text):
    assert public_address(ipaddress.ip_address(text)) is True


async def test_the_resolver_refuses_a_scope_id():
    with pytest.raises(ReadError):
        await reader.resolve_host("fe80::1%eth0", 80)
    with pytest.raises(ReadError):
        await reader.resolve_host("[fe80::1%eth0]", 80)
    assert await reader.resolve_host("[::1]", 80) == [ipaddress.ip_address("::1")]


# 2-5. the guard

async def test_a_name_that_resolves_to_loopback_is_refused_with_the_default_policy(site):
    client = Reader(ports={site.port}, resolve=lambda host, port: [LOOPBACK])
    with pytest.raises(ReadError):
        await client.read(f"http://evil.example:{site.port}/")
    await client.aclose()
    assert site.connections == 0


@pytest.mark.parametrize("order", [("1.1.1.1", "127.0.0.1"), ("127.0.0.1", "1.1.1.1")])
async def test_a_mixed_answer_is_refused(site, order):
    answer = [ipaddress.ip_address(text) for text in order]
    client = Reader(ports={site.port}, resolve=lambda host, port: answer)
    with pytest.raises(ReadError):
        await client.read(f"http://mixed.example:{site.port}/")
    await client.aclose()
    assert site.connections == 0


class RecordingBackend(httpcore.AsyncNetworkBackend):
    def __init__(self):
        self.connects = []

    async def connect_tcp(self, host, port, timeout=None, local_address=None, socket_options=None):
        self.connects.append((host, port))
        raise httpcore.ConnectError("recorded")

    async def connect_unix_socket(self, path, timeout=None, socket_options=None):
        raise AssertionError("unix sockets must never be reached")

    async def sleep(self, seconds):
        await asyncio.sleep(seconds)


async def test_dns_rebinding_connects_to_the_address_that_was_checked():
    calls = []

    def resolve(host, port):
        calls.append(host)
        return [ipaddress.ip_address("1.1.1.1" if len(calls) == 1 else "127.0.0.1")]

    inner = RecordingBackend()
    backend = GuardedBackend(allow=lambda a: str(a) == "1.1.1.1", resolve=resolve, ports={80}, inner=inner)
    with pytest.raises(httpcore.ConnectError):
        await backend.connect_tcp("rebind.example", 80)
    assert inner.connects == [("1.1.1.1", 80)]  # one resolution served both the check and the connection
    assert len(calls) == 1
    with pytest.raises(ReadError):  # the next lookup answers loopback, which the policy does not allow
        await backend.connect_tcp("rebind.example", 80)
    assert inner.connects == [("1.1.1.1", 80)]


async def test_the_backend_tries_the_next_checked_address_and_refuses_other_ports_and_unix_sockets():
    inner = RecordingBackend()
    first, second = ipaddress.ip_address("1.1.1.1"), ipaddress.ip_address("8.8.8.8")
    backend = GuardedBackend(allow=public_address, resolve=lambda h, p: [first, second], ports={80}, inner=inner)
    with pytest.raises(httpcore.ConnectError):
        await backend.connect_tcp("two.example", 80)
    assert inner.connects == [("1.1.1.1", 80), ("8.8.8.8", 80)]
    with pytest.raises(ReadError):
        await backend.connect_tcp("two.example", 8080)
    with pytest.raises(ReadError):
        await backend.connect_unix_socket("/var/run/docker.sock")
    empty = GuardedBackend(resolve=lambda h, p: [], ports={80}, inner=inner)
    with pytest.raises(ReadError):
        await empty.connect_tcp("none.example", 80)


async def test_the_guard_is_in_the_connection_path(site):
    site.html("/page")
    client = Reader(allow=lambda address: False, ports={site.port})
    with pytest.raises(ReadError):
        await client.read(site.url("/page"))
    await client.aclose()
    assert site.connections == 0


# 6. ports and schemes

@pytest.mark.parametrize("url", [
    "ftp://127.0.0.1/x", "file:///etc/passwd", "http://user:pw@127.0.0.1:{port}/", "http://127.0.0.1:{other}/",
    "http://127.0.0.1/", "https://127.0.0.1/", "http:///nohost", "http://[::1", "javascript:alert(1)"])
async def test_bad_urls_never_connect(site, url):
    client = open_reader(site)
    with pytest.raises(ReadError):
        await client.read(url.format(port=site.port, other=site.port + 1))
    await client.aclose()
    assert site.connections == 0


# 7. redirects

async def test_three_redirects_are_followed_and_the_final_url_is_kept(site):
    site.routes["/r1"] = (302, {"Location": "/r2"}, b"")
    site.routes["/r2"] = (301, {"Location": site.url("/r3")}, b"")
    site.routes["/r3"] = (307, {"Location": "/final"}, b"")
    site.html("/final")
    page = await read(site, "/r1")
    assert page.url == site.url("/final")
    assert "harbour authority" in page.text


async def test_four_redirects_raise(site):
    for number in range(1, 5):
        site.routes[f"/r{number}"] = (302, {"Location": f"/r{number + 1}"}, b"")
    site.html("/r5")
    with pytest.raises(ReadError):
        await read(site, "/r1")


@pytest.mark.parametrize("location", [
    "file:///etc/passwd", "ftp://127.0.0.1/", "http://127.0.0.1:{other}/x", "http://127.0.0.1:{port}/a b",
    "http://127.0.0.1:{port}/a\\b", "http://user:pw@127.0.0.1:{port}/", ""])
async def test_bad_redirects_raise(site, location):
    site.routes["/r"] = (302, {"Location": location.format(port=site.port, other=site.port + 1)}, b"")
    site.html("/a")
    with pytest.raises(ReadError):
        await read(site, "/r")
    assert site.requests == ["/r"]


async def test_a_redirect_into_a_disallowed_address_raises(site):
    site.routes["/r"] = (302, {"Location": f"http://internal.example:{site.port}/x"}, b"")

    def resolve(host, port):
        return [LOOPBACK] if host == "127.0.0.1" else [ipaddress.ip_address("10.0.0.5")]

    with pytest.raises(ReadError):
        await read(site, "/r", allow=lambda address: str(address) == "127.0.0.1", resolve=resolve)
    assert site.requests == ["/r"]  # the second hop never connected


# 8. size

async def test_declared_and_undeclared_oversize_html_raise(site):
    big = b"<p>" + b"x" * (reader.MAX_HTML_BYTES + 1024) + b"</p>"
    site.routes["/declared"] = (200, {"Content-Type": "text/html"}, big)

    def undeclared(handler):
        handler.send_response(200)
        handler.send_header("Content-Type", "text/html")
        handler.send_header("Connection", "close")
        handler.end_headers()
        handler.close_connection = True
        for _ in range(0, len(big), 65536):
            handler.wfile.write(b"x" * 65536)

    site.routes["/undeclared"] = undeclared
    for path in ("/declared", "/undeclared"):
        with pytest.raises(ReadError):
            await read(site, path)


async def test_a_gzip_bomb_is_stopped_by_the_decoder_limit(site, monkeypatch):
    calls = []
    real = zlib.decompressobj

    class Spy:
        def __init__(self, *args, **kwargs):
            self._inner = real(*args, **kwargs)

        def decompress(self, data, max_length=0):
            calls.append(max_length)
            return self._inner.decompress(data, max_length)

        def __getattr__(self, name):
            return getattr(self._inner, name)

    monkeypatch.setattr(reader.zlib, "decompressobj", Spy)
    monkeypatch.setattr(reader, "MAX_HTML_BYTES", 100_000)
    bomb = gzip.compress(b"<p>" + b"a" * (50 * 1024 * 1024))
    assert len(bomb) < 100_000
    site.routes["/bomb"] = (200, {"Content-Type": "text/html", "Content-Encoding": "gzip"}, bomb)
    with pytest.raises(ReadError):
        await read(site, "/bomb")
    assert calls and all(1 <= length <= 100_001 for length in calls)


# 9. content types

async def test_unsupported_types_raise_and_text_and_pdf_are_extracted(site):
    site.routes["/img"] = (200, {"Content-Type": "image/png"}, b"\x89PNG" + b"0" * 500)
    with pytest.raises(ReadError):
        await read(site, "/img")
    site.routes["/plain"] = (200, {"Content-Type": "text/plain; charset=utf-8"},
                             ("plain text line. " * 30).encode())
    assert (await read(site, "/plain")).text.startswith("plain text line.")
    lines = [f"Line {n} of the generated report about quarterly harbour freight volumes." for n in range(8)]
    site.routes["/doc.pdf"] = (200, {"Content-Type": "application/pdf"}, make_pdf(lines, "Freight report"))
    page = await read(site, "/doc.pdf")
    assert page.title == "Freight report"
    assert "quarterly harbour freight" in page.text


# 10. extraction

async def test_an_article_is_extracted_without_navigation_and_footer(site):
    site.html("/article")
    page = await read(site, "/article")
    assert "rail link" in page.text and "public consultation" in page.text
    assert "NAVJUNK" not in page.text and "FOOTERJUNK" not in page.text
    assert page.title == "Harbour review shows record freight"
    assert page.published == "2026-11-03"


async def test_a_page_with_little_text_raises(site):
    site.html("/short", "<html><body><article><p>Just one short line of text.</p></article></body></html>")
    with pytest.raises(ReadError):
        await read(site, "/short")


async def test_text_is_cut_to_the_source_limit(site):
    paragraph = "Long sentence number {n} describes another detail of the harbour expansion in careful prose. "
    body = "<html><body><article>" + "".join(
        f"<p>{paragraph.format(n=n)}</p>" for n in range(400)) + "</article></body></html>"
    site.html("/long", body)
    page = await read(site, "/long")
    assert len(page.text) == reader.MAX_SOURCE_CHARS


# 11. timeout

async def test_a_slow_page_times_out(site):
    def slow(handler):
        time.sleep(2)
        handler.send_response(200)
        handler.send_header("Content-Length", "0")
        handler.end_headers()

    site.routes["/slow"] = slow
    started = time.monotonic()
    with pytest.raises(ReadError):
        await read(site, "/slow", timeout=0.5)
    assert time.monotonic() - started < 1.5


# 12. decoding edge cases

async def test_decoding_edge_cases(site):
    document = ARTICLE.encode()
    packed = gzip.compress(document)
    zlib_deflate = zlib.compress(document)
    raw = zlib.compressobj(wbits=-15)
    raw_deflate = raw.compress(document) + raw.flush()
    headers = {"Content-Type": "text/html"}
    site.routes["/gzip"] = (200, {**headers, "Content-Encoding": "gzip"}, packed)
    site.routes["/zlib"] = (200, {**headers, "Content-Encoding": "deflate"}, zlib_deflate)
    site.routes["/raw"] = (200, {**headers, "Content-Encoding": "deflate"}, raw_deflate)
    site.routes["/truncated"] = (200, {**headers, "Content-Encoding": "gzip"}, packed[:len(packed) // 2])
    site.routes["/garbage"] = (200, {**headers, "Content-Encoding": "gzip"}, packed + b"trailing garbage")
    site.routes["/twice"] = (200, {**headers, "Content-Encoding": "gzip, gzip"}, gzip.compress(packed))
    site.routes["/br"] = (200, {**headers, "Content-Encoding": "br"}, b"whatever")
    site.routes["/corrupt"] = (200, {**headers, "Content-Encoding": "gzip"}, b"not gzip at all")
    for path in ("/gzip", "/zlib", "/raw"):
        assert "rail link" in (await read(site, path)).text
    for path in ("/truncated", "/garbage", "/twice", "/br", "/corrupt"):
        with pytest.raises(ReadError):
            await read(site, path)


# 13. extractor isolation

async def test_the_extractor_child_has_no_network(monkeypatch):
    monkeypatch.setenv("SISYPHOS_EXTRACT_SELFTEST", "1")
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(1)
    listener.settimeout(0.5)
    try:
        result = await reader.extract("selftest-network", str(listener.getsockname()[1]), b"")
        assert result["text"].startswith("blocked")
        with pytest.raises(socket.timeout):
            listener.accept()  # nothing connected
    finally:
        listener.close()


async def test_a_stuck_extractor_is_killed(monkeypatch):
    monkeypatch.setenv("SISYPHOS_EXTRACT_SELFTEST", "1")
    monkeypatch.setattr(reader, "EXTRACT_TIMEOUT_SECONDS", 1.0)
    started = time.monotonic()
    with pytest.raises(ReadError):
        await reader.extract("selftest-sleep", "", b"")
    assert time.monotonic() - started < 5


async def test_selftest_kinds_are_refused_without_the_environment_variable(monkeypatch):
    monkeypatch.delenv("SISYPHOS_EXTRACT_SELFTEST", raising=False)
    for kind in ("selftest-network", "selftest-sleep"):
        with pytest.raises(ReadError):
            await reader.extract(kind, "1", b"")


# 14. keep-alive off

async def test_every_read_opens_a_new_connection(site):
    site.html("/a")
    client = open_reader(site)
    await client.read(site.url("/a"))
    await client.read(site.url("/a"))
    await client.aclose()
    assert site.connections == 2


# 15. seccomp sandbox in the extractor child

X86_ONLY = pytest.mark.skipif(platform.machine() != "x86_64", reason="the seccomp filter is x86_64 only")


def test_the_seccomp_program_has_the_exact_layout():
    program = extract_module.seccomp_program()
    assert program[0] == (0x20, 0, 0, 4)                          # load arch
    assert program[1] == (0x15, 1, 0, 0xC000003E)                 # AUDIT_ARCH_X86_64 else fall into the kill
    assert program[2] == (0x06, 0, 0, 0x80000000)                 # SECCOMP_RET_KILL_PROCESS
    assert program[3] == (0x20, 0, 0, 0)                          # load nr
    assert program[4][0::3] == (0x35, 0x40000000)                 # x32 -> deny
    # socket, socketpair, io_uring_setup, ptrace, process_vm_readv/writev, pidfd_getfd
    assert [item[3] for item in program[5:12]] == [41, 53, 425, 101, 310, 311, 438]
    assert all(item[0] == 0x15 and item[2] == 0 for item in program[5:12])
    assert program[12] == (0x06, 0, 0, 0x7FFF0000)                # allow
    assert program[13] == (0x06, 0, 0, 0x00050001)                # ERRNO | EPERM
    assert len(program) == 14
    for index in range(4, 12):  # every deny jump lands on the last instruction
        assert index + 1 + program[index][1] == 13


@X86_ONLY
async def test_the_child_cannot_open_a_socket_even_through_the_c_module(monkeypatch):
    monkeypatch.setenv("SISYPHOS_EXTRACT_SELFTEST", "1")
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(1)
    listener.settimeout(0.5)
    try:
        result = await reader.extract("selftest-seccomp", str(listener.getsockname()[1]), b"")
        assert result["text"] == "socket=errno1 socketpair=errno1 process_vm=errno1 seccomp=2"  # EPERM, filter mode active
        with pytest.raises(socket.timeout):
            listener.accept()  # nothing connected
    finally:
        listener.close()


@X86_ONLY
def test_a_failing_prctl_makes_the_child_exit_with_sandbox_failed(monkeypatch, capsys):
    def broken():
        raise OSError(1, "no")

    monkeypatch.setattr(extract_module, "install_seccomp", broken)
    # main() runs in this process here: its child limits (10 s CPU, 1.5 GiB, 32 files) would land on the test
    # runner itself, and the kernel kills the whole suite once its CPU time passes 10 s.
    monkeypatch.setattr(extract_module, "apply_limits", lambda: None)
    assert extract_module.main(["text", "http://x.invalid/"]) == 1
    assert '"sandbox_failed"' in capsys.readouterr().out


# 16. bounded cleanup

async def test_a_flooding_child_is_cut_off_and_reaped(monkeypatch):
    monkeypatch.setenv("SISYPHOS_EXTRACT_SELFTEST", "1")
    procs = []
    real = asyncio.create_subprocess_exec

    async def spy(*args, **kwargs):
        procs.append(await real(*args, **kwargs))
        return procs[-1]

    monkeypatch.setattr(reader.asyncio, "create_subprocess_exec", spy)
    started = time.monotonic()
    with pytest.raises(ReadError, match="too large"):
        await reader.extract("selftest-flood", "", b"")
    assert time.monotonic() - started < 5
    assert procs and procs[0].returncode is not None  # reaped, not left as a zombie


async def test_a_timed_out_child_is_reaped(monkeypatch):
    monkeypatch.setenv("SISYPHOS_EXTRACT_SELFTEST", "1")
    monkeypatch.setattr(reader, "EXTRACT_TIMEOUT_SECONDS", 0.5)
    procs = []
    real = asyncio.create_subprocess_exec

    async def spy(*args, **kwargs):
        procs.append(await real(*args, **kwargs))
        return procs[-1]

    monkeypatch.setattr(reader.asyncio, "create_subprocess_exec", spy)
    with pytest.raises(ReadError):
        await reader.extract("selftest-sleep", "", b"")
    assert procs[0].returncode is not None


# 17. PolicyError versus plain ReadError

@pytest.mark.parametrize("url", [
    "ftp://127.0.0.1/x", "file:///etc/passwd", "http://user:pw@127.0.0.1:{port}/", "http://127.0.0.1:{other}/",
    "http:///nohost", "http://[::1", "javascript:alert(1)", "http:evil.test", "http://127.0.0.1:{port}/" + "a" * 5000])
async def test_policy_refusals_raise_policy_error(site, url):
    client = open_reader(site)
    with pytest.raises(PolicyError):
        await client.read(url.format(port=site.port, other=site.port + 1))
    await client.aclose()


@pytest.mark.parametrize("location", [
    "file:///etc/passwd", "http:evil.test", "javascript:alert(1)", "http://127.0.0.1:{other}/x",
    "http://user:pw@127.0.0.1:{port}/", "http://127.0.0.1:{port}/a b", ""])
async def test_unusable_redirects_raise_policy_error(site, location):
    site.routes["/r"] = (302, {"Location": location.format(port=site.port, other=site.port + 1)}, b"")
    with pytest.raises(PolicyError):
        await read(site, "/r")


async def test_address_and_resolver_refusals_raise_policy_error(site):
    client = Reader(ports={site.port}, resolve=lambda host, port: [LOOPBACK])
    with pytest.raises(PolicyError):
        await client.read(f"http://evil.example:{site.port}/")
    await client.aclose()
    with pytest.raises(PolicyError):
        await reader.resolve_host("fe80::1%eth0", 80)
    with pytest.raises(PolicyError):
        await GuardedBackend(ports={80}).connect_unix_socket("/var/run/docker.sock")
    with pytest.raises(PolicyError):
        await GuardedBackend(ports={80}).connect_tcp("x.example", 8080)


async def test_fetch_failures_are_plain_read_errors(site):
    site.routes["/missing"] = (404, {}, b"")
    site.routes["/img"] = (200, {"Content-Type": "image/png"}, b"0" * 500)
    for path in ("/missing", "/img"):
        with pytest.raises(ReadError) as caught:
            await read(site, path)
        assert not isinstance(caught.value, PolicyError)
    with pytest.raises(ReadError) as caught:  # a connection refused on an allowed port is a fetch failure
        await Reader(allow=ALLOW_ALL, ports={1}).read("http://127.0.0.1:1/")
    assert not isinstance(caught.value, PolicyError)


# 18. per-instance semaphores and bounded DNS

async def test_the_extractor_semaphore_belongs_to_the_reader(site):
    assert not hasattr(reader, "_EXTRACT_SLOTS")
    site.html("/a")
    client = open_reader(site)
    assert client._extract_slots is None
    await client.read(site.url("/a"))
    assert isinstance(client._extract_slots, asyncio.Semaphore)
    await client.aclose()
    assert open_reader(site)._extract_slots is None


async def test_a_dns_timeout_is_a_plain_read_error(monkeypatch):
    monkeypatch.setattr(reader, "DNS_TIMEOUT_SECONDS", 0.2)

    async def stuck(host, port):
        await asyncio.sleep(30)

    backend = GuardedBackend(resolve=stuck, ports={80}, inner=RecordingBackend())
    started = time.monotonic()
    with pytest.raises(ReadError) as caught:
        await backend.connect_tcp("slow.example", 80)
    assert not isinstance(caught.value, PolicyError)
    assert time.monotonic() - started < 2


async def test_dns_lookups_are_limited_to_eight_at_once():
    running = peak = 0

    async def resolve(host, port):
        nonlocal running, peak
        running += 1
        peak = max(peak, running)
        await asyncio.sleep(0.05)
        running -= 1
        return [ipaddress.ip_address("1.1.1.1")]

    backend = GuardedBackend(resolve=resolve, ports={80}, inner=RecordingBackend())

    async def one():
        with pytest.raises(httpcore.ConnectError):
            await backend.connect_tcp("many.example", 80)

    await asyncio.gather(*(one() for _ in range(20)))
    assert peak == 8
