"""Read web pages for web search without becoming an SSRF proxy (spec §7.1 step 3, §7.3, P2 E2-E5)."""

import asyncio
import contextlib
import inspect
import ipaddress
import json
import logging
import os
import socket
import ssl
import sys
import zlib
from dataclasses import dataclass
from urllib.parse import urljoin

import certifi
import httpcore
import httpx

from .extract import KINDS, MAX_SOURCE_CHARS, SELFTEST_ENV

LOG = logging.getLogger(__name__)

MAX_HTML_BYTES = 3 * 1024 * 1024
MAX_PDF_BYTES = 10 * 1024 * 1024
MAX_REDIRECTS = 3
PAGE_TIMEOUT_SECONDS = 10.0
EXTRACT_TIMEOUT_SECONDS = 8.0
MAX_EXTRACT_OUTPUT = 256 * 1024
MIN_TEXT_CHARS = 200
ALLOWED_PORTS = frozenset({80, 443})
USER_AGENT = "Mozilla/5.0 (compatible; Sisyphos/1.0)"
ACCEPT = "text/html,application/xhtml+xml,application/pdf;q=0.9,text/plain;q=0.8,*/*;q=0.1"
REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
HTML_TYPES = frozenset({"text/html", "application/xhtml+xml", ""})
MAX_URL_CHARS = 4096
EXTRACT_SLOTS = 4
DNS_SLOTS = 8
DNS_TIMEOUT_SECONDS = 5.0
CLEANUP_SECONDS = 2.0
# Transition ranges that can smuggle an IPv4 address past the checks (E3).
REFUSED_V6_NETWORKS = tuple(ipaddress.ip_network(n) for n in (
    "2002::/16", "2001::/32", "64:ff9b::/96", "64:ff9b:1::/48"))


class ReadError(Exception):
    """The page could not be read. The message is for logs, never for the phone.

    `code` is the extractor's own error code when the child reported one, "timeout" when it was killed.
    """

    code: str | None = None


class PolicyError(ReadError):
    """The URL, its port or its address is refused by policy (spec §7.3), as opposed to a failed fetch.

    Web search drops such a hit entirely: its URL is never shown as a source, not even as a snippet.
    """


def public_address(address) -> bool:
    """E3: globally routable; IPv4-mapped IPv6 is judged by its IPv4 address."""
    if isinstance(address, str):
        try:
            address = ipaddress.ip_address(address)
        except ValueError:
            return False
    if address.version == 6:
        if address.ipv4_mapped is not None:
            address = address.ipv4_mapped
        elif address.scope_id or address.is_site_local or any(address in network for network in REFUSED_V6_NETWORKS):
            return False
    return bool(address.is_global and not (address.is_multicast or address.is_loopback or address.is_link_local
                                           or address.is_unspecified or address.is_reserved or address.is_private))


async def resolve_host(host: str, port: int) -> list:
    """Default resolver: an IP literal is used as is, a name goes through getaddrinfo (scope ids are refused)."""
    literal = host[1:-1] if host.startswith("[") and host.endswith("]") else host
    if "%" in literal:
        raise PolicyError("address with a scope id")
    try:
        return [ipaddress.ip_address(literal)]
    except ValueError:
        pass
    try:
        infos = await asyncio.get_running_loop().getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except OSError as exc:
        raise ReadError(f"cannot resolve host: {exc}") from None
    addresses = []
    for info in infos:
        text = str(info[4][0])
        if "%" in text:
            raise PolicyError("address with a scope id")
        try:
            address = ipaddress.ip_address(text)
        except ValueError:
            raise PolicyError("unparseable address") from None
        if address not in addresses:
            addresses.append(address)
    return addresses


class GuardedBackend(httpcore.AsyncNetworkBackend):
    """E2: resolves every host itself, refuses unless every address passes `allow`, connects to a checked address."""

    def __init__(self, allow=public_address, resolve=None, ports=ALLOWED_PORTS, inner=None):
        self._allow = allow
        self._resolve = resolve or resolve_host
        self._ports = frozenset(ports)
        self._inner = inner or httpcore.AnyIOBackend()
        self._dns_slots: asyncio.Semaphore | None = None  # created lazily, inside the running loop

    async def _lookup(self, host: str, port: int) -> list:
        if self._dns_slots is None:
            self._dns_slots = asyncio.Semaphore(DNS_SLOTS)
        async with self._dns_slots:
            try:
                answer = self._resolve(host, port)
                return list(await asyncio.wait_for(answer, DNS_TIMEOUT_SECONDS) if inspect.isawaitable(answer)
                            else answer)
            except TimeoutError:
                raise ReadError("name resolution timed out") from None

    async def connect_tcp(self, host, port, timeout=None, local_address=None, socket_options=None):
        if port not in self._ports:
            raise PolicyError(f"port {port} is not allowed")
        addresses = await self._lookup(host, port)
        if not addresses:
            raise ReadError("host has no address")
        if not all(self._allow(address) for address in addresses):
            raise PolicyError("host resolves to an address that is not allowed")
        last: Exception | None = None
        for address in addresses:
            try:
                return await self._inner.connect_tcp(str(address), port, timeout=timeout,
                                                     local_address=local_address, socket_options=socket_options)
            except (httpcore.ConnectError, httpcore.ConnectTimeout) as exc:
                last = exc
        raise last  # type: ignore[misc]  # addresses is non-empty, so a connect error was recorded

    async def connect_unix_socket(self, path, timeout=None, socket_options=None):
        raise PolicyError("unix sockets are not allowed")

    async def sleep(self, seconds):
        await self._inner.sleep(seconds)


@dataclass(frozen=True)
class Page:
    url: str               # final URL after redirects
    title: str | None
    text: str              # at most MAX_SOURCE_CHARS
    published: str | None  # ISO date if known


class _Decoder:
    """Bounded Content-Encoding decoder (E4): output is capped with max_length, never unlimited."""

    def __init__(self, encoding: str, limit: int):
        self._encoding = encoding
        self._limit = limit
        self._inflater = None
        self._head = b""
        self.out = bytearray()

    def _start(self, head: bytes) -> None:
        if self._encoding == "gzip":
            self._inflater = zlib.decompressobj(wbits=31)
        else:
            zlib_header = len(head) >= 2 and head[0] & 0x0F == 8 and ((head[0] << 8) | head[1]) % 31 == 0
            self._inflater = zlib.decompressobj() if zlib_header else zlib.decompressobj(wbits=-15)

    def feed(self, chunk: bytes) -> None:
        if not chunk:
            return
        if self._encoding == "identity":
            self.out += chunk
        else:
            if self._inflater is None:
                self._head += chunk
                if self._encoding == "deflate" and len(self._head) < 2:
                    return
                chunk, self._head = self._head, b""
                self._start(chunk)
            try:
                self.out += self._inflater.decompress(chunk, self._limit - len(self.out) + 1)
            except zlib.error:
                raise ReadError("corrupt compressed body") from None
            if self._inflater.unconsumed_tail:
                raise ReadError("decoded body is too large")
            if self._inflater.unused_data:
                raise ReadError("data after the end of the compressed stream")
        if len(self.out) > self._limit:
            raise ReadError("decoded body is too large")

    def finish(self) -> bytes:
        if self._encoding != "identity" and not (self._inflater is not None and self._inflater.eof):
            raise ReadError("truncated compressed body")
        return bytes(self.out)


async def _read_output(proc: asyncio.subprocess.Process, limit: int) -> bytes:
    data = b""
    while True:
        chunk = await proc.stdout.read(65536)
        if not chunk:
            return data
        data += chunk
        if len(data) > limit:
            raise ReadError("extractor output is too large")


async def _write_input(proc: asyncio.subprocess.Process, body: bytes) -> None:
    try:
        proc.stdin.write(body)
        await proc.stdin.drain()
        proc.stdin.close()
        await proc.stdin.wait_closed()
    except (BrokenPipeError, ConnectionResetError):
        pass  # the child quit early; its exit status and output tell why


async def _cleanup(proc: asyncio.subprocess.Process, writer: asyncio.Task) -> None:
    """Kill the child, stop feeding it, discard what it still wrote and reap it, all within CLEANUP_SECONDS."""
    if proc.returncode is None:
        try:
            proc.kill()
        except ProcessLookupError:
            pass
    writer.cancel()

    async def drain_and_reap() -> None:
        while await proc.stdout.read(65536):
            pass
        await proc.wait()

    try:
        await asyncio.wait_for(drain_and_reap(), CLEANUP_SECONDS)
    except (TimeoutError, OSError):
        LOG.warning("extractor child did not exit promptly after kill")
    try:
        await asyncio.wait_for(proc.wait(), CLEANUP_SECONDS)
    except TimeoutError:
        LOG.warning("extractor child could not be reaped")


async def extract(kind: str, url: str, body: bytes, slots: asyncio.Semaphore | None = None, *,
                  timeout: float | None = None, max_output: int | None = None) -> dict:
    """Run the extractor child (E5). Returns its JSON object; raises ReadError on any failure.

    `slots` bounds how many children run at once; the Reader owns it (a semaphore belongs to one event loop).
    `timeout` (seconds, wall clock) and `max_output` (bytes) default to the web page limits.
    """
    env = {"PATH": "/usr/bin:/bin"}
    if os.environ.get(SELFTEST_ENV) == "1":  # only tests set this; the gateway's own environment never does
        env[SELFTEST_ENV] = "1"
    async with slots if slots is not None else contextlib.nullcontext():
        proc = await asyncio.create_subprocess_exec(
            sys.executable, "-I", "-m", "sisyphos_gateway.extract", kind, url,
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
            cwd="/", env=env)
        writer = asyncio.ensure_future(_write_input(proc, body))
        try:
            async with asyncio.timeout(timeout or EXTRACT_TIMEOUT_SECONDS):
                output = await _read_output(proc, max_output or MAX_EXTRACT_OUTPUT)
                await proc.wait()
        except TimeoutError:
            error = ReadError("extraction timed out")
            error.code = "timeout"
            raise error from None
        finally:
            await _cleanup(proc, writer)
    try:
        result = json.loads(output)
    except ValueError:
        raise ReadError("extractor returned invalid output") from None
    if not isinstance(result, dict) or "error" in result or proc.returncode != 0:
        code = result.get("error") if isinstance(result, dict) else None
        error = ReadError(f"extraction failed: {code or proc.returncode}")
        error.code = code if isinstance(code, str) else None
        raise error
    text = result.get("text")
    if not isinstance(text, str):
        raise ReadError("extractor returned no text")
    if kind in KINDS and len(text.strip()) < MIN_TEXT_CHARS:
        raise ReadError("page has too little text")
    return result


class Reader:
    def __init__(self, *, allow=public_address, ports=ALLOWED_PORTS, resolve=None, timeout=PAGE_TIMEOUT_SECONDS):
        self._ports = frozenset(ports)
        self._timeout = timeout
        self._extract_slots: asyncio.Semaphore | None = None  # created lazily, inside the running loop
        transport = httpx.AsyncHTTPTransport(trust_env=False, retries=0)
        # httpx has no hook for a network backend, but its transport only calls `self._pool.handle_async_request`,
        # so the pool is replaced. The version pins in requirements.lock keep `_pool` stable, and
        # test_the_guard_is_in_the_connection_path fails if it ever stops being used.
        transport._pool = httpcore.AsyncConnectionPool(
            ssl_context=ssl.create_default_context(cafile=certifi.where()), http1=True, http2=False,
            max_connections=16, max_keepalive_connections=0,  # no keep-alive: every request is re-checked
            network_backend=GuardedBackend(allow, resolve, self._ports))
        self._client = httpx.AsyncClient(
            transport=transport, follow_redirects=False, trust_env=False, timeout=httpx.Timeout(timeout),
            headers={"User-Agent": USER_AGENT, "Accept": ACCEPT, "Accept-Encoding": "gzip, deflate"})

    async def aclose(self) -> None:
        await self._client.aclose()

    def _check_url(self, url: str) -> None:
        if len(url) > MAX_URL_CHARS:
            raise PolicyError("url is too long")
        try:
            parsed = httpx.URL(url)
        except httpx.InvalidURL:
            raise PolicyError("invalid url") from None
        if parsed.scheme not in ("http", "https"):
            raise PolicyError("only http and https are allowed")
        if not parsed.host:
            raise PolicyError("url has no host")
        if parsed.userinfo:
            raise PolicyError("credentials in the url")
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        if port not in self._ports:
            raise PolicyError(f"port {port} is not allowed")

    async def read(self, url: str) -> Page:
        try:
            async with asyncio.timeout(self._timeout):
                final_url, kind, body = await self._fetch(url)
        except TimeoutError:
            raise ReadError("page timed out") from None
        except httpx.HTTPError as exc:
            raise ReadError(f"fetch failed: {type(exc).__name__}") from None
        if self._extract_slots is None:
            self._extract_slots = asyncio.Semaphore(EXTRACT_SLOTS)
        result = await extract(kind, final_url, body, self._extract_slots)
        title = result.get("title")
        published = result.get("published")
        return Page(url=final_url, title=title if isinstance(title, str) else None,
                    text=result["text"].strip()[:MAX_SOURCE_CHARS],
                    published=published if isinstance(published, str) else None)

    @contextlib.asynccontextmanager
    async def _stream(self, url: str):
        try:
            async with self._client.stream("GET", url) as response:
                yield response
        except httpx.InvalidURL:  # httpx rejects e.g. "http:evil.test" when it builds the request
            raise PolicyError("invalid url") from None

    async def _fetch(self, url: str) -> tuple[str, str, bytes]:
        current = url
        for hops in range(MAX_REDIRECTS + 1):
            self._check_url(current)
            async with self._stream(current) as response:
                if response.status_code in REDIRECT_STATUSES:
                    if hops == MAX_REDIRECTS:
                        raise ReadError("too many redirects")
                    location = response.headers.get("location", "").strip()
                    if not location or any(ord(c) <= 0x20 or ord(c) == 0x7F or c == "\\" for c in location):
                        raise PolicyError("unusable redirect location")
                    try:
                        current = urljoin(current, location)
                    except ValueError:
                        raise PolicyError("unusable redirect location") from None
                    continue
                if response.status_code != 200:
                    raise ReadError(f"status {response.status_code}")
                kind, limit = self._kind_and_limit(response)
                return current, kind, await self._read_body(response, limit)
        raise ReadError("too many redirects")  # unreachable: the loop returns or raises

    @staticmethod
    def _kind_and_limit(response: httpx.Response) -> tuple[str, int]:
        content_type = response.headers.get("content-type", "").split(";")[0].strip().lower()
        if content_type == "application/pdf":
            kind, limit = "pdf", MAX_PDF_BYTES
        elif content_type in HTML_TYPES:
            kind, limit = "html", MAX_HTML_BYTES
        elif content_type == "text/plain":
            kind, limit = "text", MAX_HTML_BYTES
        else:
            raise ReadError(f"unsupported content type {content_type}")
        declared = response.headers.get("content-length", "")
        if declared.isdigit() and int(declared) > limit:
            raise ReadError("declared length is too large")
        return kind, limit

    @staticmethod
    async def _read_body(response: httpx.Response, limit: int) -> bytes:
        encodings = response.headers.get_list("content-encoding")
        if len(encodings) > 1:
            raise ReadError("more than one content encoding")
        encoding = encodings[0].strip().lower() if encodings else "identity"
        if encoding == "":
            encoding = "identity"
        if encoding not in ("identity", "gzip", "deflate"):
            raise ReadError(f"unsupported content encoding {encoding[:20]}")
        decoder = _Decoder(encoding, limit)
        raw = 0
        async for chunk in response.aiter_raw():
            raw += len(chunk)
            if raw > limit:
                raise ReadError("body is too large")
            decoder.feed(chunk)
        return decoder.finish()
