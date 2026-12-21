# P2: Web Search Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A run with `web: true` searches the web through a local SearXNG, reads the top pages without becoming an SSRF proxy, and answers from numbered sources with `[n]` citations (spec §7).

**Architecture:**
- **SearXNG** runs in Docker on `127.0.0.1:8890` with a pinned image digest, limiter off and JSON output. Its engines are the ones measured to work from the server's IP.
- **The gateway's `WebSearch`** (replacing `NullSearch`) handles each `web: true` run in this order:
  1. Rewrite the query with the run's own model, but only when there is history.
  2. Ask SearXNG, at most 1 query per second, with a 20-minute cache, keeping at most 8 unique URLs and at most 2 per domain.
  3. Read the first 4 pages in parallel with `reader.Reader`.
  4. Return `Source`s, using the SearXNG snippet for pages that could not be read.
- **`reader.Reader`** fetches pages over a guarded httpcore network backend. The backend resolves every host itself, refuses any address that is not public, and connects to the exact address it checked. SNI and Host stay the original name. Every redirect opens a new connection, so the same check runs again.
- **Bodies** are read raw and decompressed with a size cap. Text is extracted with trafilatura (HTML) or pypdf (PDF) in a worker thread.
- **The run** fits the sources into the remaining context budget, publishes `run.sources` (only the sources the model will see), and generates.

**Tech Stack:** Python 3.12, httpx 0.29 / httpcore 1.0 (guarded network backend), trafilatura (HTML text extraction), pypdf, SearXNG (Docker image `searxng/searxng@sha256:2b47da01dfc34514f5ccd2f1e20e0577393ab357647e1aeeef3154b8b34275e7`).

**Spec:** `docs/superpowers/specs/2026-12-21-sisyphos-mobile-v1-design.md` §7 (web search), §5.2.2 (`run.status` stages `searching`, `reading`), §11. The `/api/v1` contract is frozen; this plan adds nothing to it.

---

## Decisions

Measured on 2026-12-21 from the server's public IP, through a throwaway SearXNG on the pinned image:

| Engine | Result |
|---|---|
| duckduckgo | OK (en and tr) |
| bing | OK |
| startpage | OK (Google-backed) |
| mojeek | OK (own index) |
| brave | returns unusable redirect URLs (`http:///go/v1/...`) |
| google | "access denied" / "Suspended" after a few queries |
| qwant | "access denied" |
| wikipedia | needs `general.contact_url`; returns infoboxes, not results |

| # | Decision | Why |
|---|---|---|
| E1 | **Engines:** duckduckgo, bing, startpage. mojeek is the documented fallback; swap it in if one engine keeps getting suspended. | Spec §7.2 allows at most 3 engines. These three were measured to work from this IP. That they draw on different indexes is not proven; compare mojeek for diversity later. |
| E2 | **The guarded backend is the SSRF boundary.** `GuardedBackend.connect_tcp` resolves the name itself (`loop.getaddrinfo`), requires **every** address to be public, and connects to an address from that same answer. httpx is used with `follow_redirects=False`; the reader follows at most 3 redirects itself, re-checking scheme and port on each. `trust_env=False`, so no proxy variables apply. | Checking and connecting with one resolution defeats DNS rebinding. Doing it in the network backend means no code path can open a connection without the check (spec §7.3). |
| E3 | **Public means:** after IPv4-mapped IPv6 is unwrapped, `is_global` and not `is_multicast`, `is_loopback`, `is_link_local`, `is_unspecified`, `is_reserved` or `is_private`. IPv6 with a scope id (`%eth0`) and the transition ranges 2002::/16 (6to4), 2001::/32 (Teredo), 64:ff9b::/96 and 64:ff9b:1::/48 (NAT64) are refused outright. Only ports 80 and 443 are allowed (checked in the URL **and** in the backend), and no credentials in the URL. | Spec §7.3. Astra: `is_global` alone lets multicast through on Python 3.12. |
| E4 | **Size limits apply to raw and decoded bytes, with separate counters.** The request sends `Accept-Encoding: gzip, deflate` (never br). The body is read raw (`aiter_raw`). There is exactly one `Content-Encoding` value (identity, gzip or deflate; anything else, or a list, is refused). It is decoded with a `zlib.decompressobj` whose `max_length` is always at least 1 (`remaining + 1`), never 0 (0 means unlimited). It is refused when output passes the limit (non-empty `unconsumed_tail`), when the stream ends without `eof`, or when `unused_data` is non-empty. `flush()` is never called. Limits are 3 MiB for HTML/text and 10 MiB for PDF. | A small compressed body cannot expand past the limit in memory (no zip bomb), and a truncated stream is not half-parsed. |
| E5 | **Extraction runs in a separate, killable process:** `python -I -m sisyphos_gateway.extract <html|pdf|text> <final_url>` with the body on stdin.<br>Before importing trafilatura or pypdf, the child sets `RLIMIT_AS` 1536 MiB, `RLIMIT_CPU` 10 s, `RLIMIT_NOFILE` 32 and `RLIMIT_CORE` 0, and replaces `socket.socket`, `socket.create_connection` and `socket.getaddrinfo` with functions that raise. It writes one JSON object (`title`, `text`, `published`) to stdout.<br>The parent kills it after 8 s wall time, reads at most 256 KiB of its output, and runs at most 4 at a time. trafilatura's fetch functions are never called. | Astra: a 10 MiB PDF or crafted HTML can exhaust the gateway, and a thread cannot be killed. A process can, and it has no network even if a parser library later grows one. |
| E6 | **Query rewrite** goes through `upstream.chat_stream` with `max_tokens 256` and temperature 0, plus the model's own "quick" options from `capabilities.yaml` (`models.<name>.quick`). Those are `chat_template_kwargs: {reasoning_effort: low}` for muse-fast (its template has no off switch) and `chat_template_kwargs: {enable_thinking: false}` for qwen3.8-27b; unknown models get none.<br>The panel may override `max_tokens` (tuning), so the gateway bounds the rewrite itself. It stops reading at the first complete non-empty line, or at 300 characters (closing the stream aborts generation upstream), within a 10 s `asyncio.timeout`.<br>It runs inside the run's existing gate slot (gather is already called under it). Any failure, timeout, empty answer or overlong answer falls back to the user's text. | Spec §7.1 step 1. Astra: muse uses `reasoning_effort`, not `enable_thinking`, and tuning can lift `max_tokens`. |
| E7 | **Budget:** `prompt.fit_sources` trims source texts to what is left of the 24k-token budget after the system prompt, user text, documents, images and a 4,000-token history reserve.<br>A source whose text fits its equal share is kept whole, however short. The 200-token minimum applies to the share: when the share falls below 200 tokens, sources are dropped from the end. The survivors are renumbered 1..n.<br>`run.sources` is published after `build_messages` succeeds and before generation, so it lists exactly what the model sees, and nothing is published when the prompt cannot be built. | Astra's P2 notes: `web: true` must not turn an answerable question into `context_too_large`, and the existing one-character-source test must keep passing. |
| E8 | **Cache:** an in-memory TTL dict keyed by (normalised query, language), 20 minutes, at most 256 entries. **Rate limit:** one SearXNG request per second through an asyncio lock. | Spec §7.2. A restart losing the cache costs nothing. |
| E9 | **Language:** `language=auto`. SearXNG detects the query language; Turkish queries were measured to return Turkish results. | No language guessing in the gateway. |
| E10 | **SearXNG deploy:** `deploy/install-searxng.sh` (root, idempotent, no repository files needed) holds the settings and the image digest.<br>It keeps an existing `secret_key`. It writes `/etc/sisyphos/searxng/settings.yml` as `root:977 0640` in a `root:977 0750` directory; 977 is the image's `searxng` uid/gid, measured. The file is created under umask 077.<br>It (re)creates the `sisyphos-searxng` container (`--restart unless-stopped`, `-p 127.0.0.1:8890:8080`, `--user 977:977`, `-e FORCE_OWNERSHIP=false`, `--cap-drop ALL`, `--security-opt no-new-privileges`, config mounted `:ro`). It does so only when the fingerprint changed: the sha256 of the settings plus the full `docker run` argument list.<br>It then checks the JSON answer: a `results` list, and it prints `unresponsive_engines`. | A loopback-only publish is unreachable from outside even though Docker bypasses ufw. The image would otherwise run its app as root and chown the config. |
| E11 | **Gateway configuration:** `SISYPHOS_SEARXNG=http://127.0.0.1:8890` enables `WebSearch`. Without it, `NullSearch` stays. The systemd unit sets it. | Tests and dev keep working without SearXNG. |
| E12 | **No query text in logs.** Log durations, query length, hit count, cache hit and error type at INFO; the query itself only at DEBUG. The `httpx` and `httpcore` loggers are set to WARNING, which also stops the per-request panel polling lines that fill the journal (measured: 160 lines during one 70 s model load). | Astra: queries come from private messages. |
| E13 | **Sources keep the final URL.** A read page's `Source.url` is `page.url` (after redirects); a snippet source keeps `hit.url`. Duplicates by final URL are removed before numbering. Source text, title, date and URL are data: `prompt._neutralise` also strips model control tokens (`<\|...\|>`, `<think>`, `</think>`) from them. The Android app takes a source card's URL from `run.sources`, never from the model's Markdown (P3 note). | Astra: a redirect to another publisher must show that publisher. |
| E14 | **`gather` keeps returning `list[Source]`.** Partial success is reported through the stage messages (`run.status` detail). A `SearchResult` type is not added in v1. | Conscious simplification; the external API does not change. |

## File structure

| Path | Responsibility |
|---|---|
| `gateway/sisyphos_gateway/reader.py` | Create. The guarded backend, `Reader.read(url) -> Page`, decoding, extraction. |
| `gateway/sisyphos_gateway/searxng.py` | Create. `SearxngClient.search(query) -> list[Hit]`, rate limit, cache, `select_hits`. |
| `gateway/sisyphos_gateway/search.py` | Modify. Add `WebSearch` (query rewrite, search, read, sources) next to `NullSearch`. |
| `gateway/sisyphos_gateway/prompt.py` | Modify. Add `source_budget` and `fit_sources`. |
| `gateway/sisyphos_gateway/runs.py` | Modify. Fit sources, then publish `run.sources`, then build messages. |
| `gateway/sisyphos_gateway/config.py`, `api.py` | Modify. `searxng_url` setting, `WebSearch` wiring, closing the clients on shutdown. |
| `gateway/pyproject.toml`, `gateway/requirements.lock` | Modify. Add `trafilatura`; regenerate the hashed lock with `deploy/make-lock.sh`. |
| `deploy/install-searxng.sh` | Create. Root, idempotent SearXNG install. |
| `deploy/systemd/sisyphos-gateway.service` | Modify. `Environment=SISYPHOS_SEARXNG=http://127.0.0.1:8890`. |
| `gateway/tests/test_reader.py`, `test_searxng.py`, `test_web_search.py` | Create. Tests. |

Conventions are as in P1a and P1b:
- English code; Turkish text for anything shown to the user.
- Lines are at most 120 characters.
- Every commit ends with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- `cd /mnt/2tb_ssd/sisyphos/gateway && .venv/bin/pytest -q`.
- No test touches the internet, `:11435` or `:11345`. Tests use local servers on 127.0.0.1, with an injected `allow` policy and ports.

---

### Task 0: P1b follow-ups found live

- `pair.show_qr`: `print(..., flush=True)` on every line, so a piped stdout shows the QR at once.
- The enrollment worker reports a bind failure as error code `port_busy`. The signer prints "Eşleştirme portu (25567) meşgul: başka bir eşleştirme penceresi açık olabilir." Add the code to `WORKER_ERRORS`, and add a test that holds the port with a listening socket.
- Commit: `pair: flush the QR, report a busy enrollment port`.

### Task 1: The guarded reader

**Files:**
- Create: `gateway/sisyphos_gateway/reader.py`
- Modify: `gateway/pyproject.toml`: add `"trafilatura>=2.0"` to `dependencies`, then `.venv/bin/pip install -e '.[dev]'`.
- Test: `gateway/tests/test_reader.py`

**Interface:**

```python
"""Read web pages for web search without becoming an SSRF proxy (spec §7.1 step 3, §7.3, P2 E2-E5)."""

MAX_HTML_BYTES = 3 * 1024 * 1024
MAX_PDF_BYTES = 10 * 1024 * 1024
MAX_REDIRECTS = 3
PAGE_TIMEOUT_SECONDS = 10.0
MAX_SOURCE_CHARS = 12_000
MIN_TEXT_CHARS = 200
ALLOWED_PORTS = frozenset({80, 443})


class ReadError(Exception):
    """The page could not be read. The message is for logs, never for the phone."""


def public_address(address) -> bool:
    """E3: globally routable; IPv4-mapped IPv6 is judged by its IPv4 address."""


class GuardedBackend(httpcore.AsyncNetworkBackend):
    """E2: resolves every host itself, refuses unless every address passes `allow`, connects to a checked address."""

    def __init__(self, allow=public_address, resolve=None): ...
    async def connect_tcp(self, host, port, timeout=None, local_address=None, socket_options=None): ...
    async def connect_unix_socket(self, path, timeout=None, socket_options=None): ...  # always ReadError
    async def sleep(self, seconds): ...


@dataclass(frozen=True)
class Page:
    url: str               # final URL after redirects
    title: str | None
    text: str              # at most MAX_SOURCE_CHARS
    published: str | None  # ISO date if known


class Reader:
    def __init__(self, *, allow=public_address, ports=ALLOWED_PORTS, resolve=None,
                 timeout=PAGE_TIMEOUT_SECONDS): ...
    async def read(self, url: str) -> Page: ...   # raises ReadError (including on timeout)
    async def aclose(self) -> None: ...
```

**Implementation notes (all required):**
- **`resolve(host, port)`** returns a list of `ipaddress` objects.
  - An IP literal (including `[v6]`) is returned as is.
  - Otherwise use `loop.getaddrinfo(host, port, type=socket.SOCK_STREAM)`, de-duplicated in order. An address with a `%scope` suffix is refused, not stripped (E3).
  - Resolution errors become `ReadError`.
- **`connect_tcp`** raises `ReadError` if `port` is not in the allowed ports, if the list is empty, or if **any** address fails `allow`. Otherwise it tries the addresses in order through an inner `httpcore.AnyIOBackend().connect_tcp(str(address), port, ...)`, and re-raises the last connect error. `GuardedBackend.__init__` takes `ports` too.
- **The client** is built as `httpx.AsyncClient(transport=transport, follow_redirects=False, trust_env=False, timeout=httpx.Timeout(timeout), headers={"User-Agent": USER_AGENT, "Accept": ..., "Accept-Encoding": "gzip, deflate"})`.
  - `transport = httpx.AsyncHTTPTransport(trust_env=False, retries=0)`. Then replace its pool: `transport._pool = httpcore.AsyncConnectionPool(ssl_context=ssl.create_default_context(cafile=certifi.where()), http1=True, http2=False, max_connections=16, max_keepalive_connections=0, network_backend=GuardedBackend(allow, resolve, ports))`. With no keep-alive, every request and every redirect opens a new, re-checked connection.
  - Add a comment that the version pins in requirements.lock keep `_pool` stable, and that `test_the_guard_is_in_the_connection_path` fails if it ever stops being used.
  - `USER_AGENT = "Mozilla/5.0 (compatible; Sisyphos/1.0)"`.
- **`read(url)`** wraps everything in `asyncio.timeout(timeout)`, turning `TimeoutError` and every `httpx.HTTPError` into `ReadError`. Its loop:
  - **Check the URL:** scheme http/https, a hostname, no userinfo, effective port in `ports`.
  - **Redirects:** `client.stream("GET", url)`. On 301/302/303/307/308, read `Location`, `urljoin` it, and continue, for at most `MAX_REDIRECTS` redirects. On any other status except 200, raise `ReadError`.
  - **Type and limit:** the content type (before `;`, lower-case) picks the limit. `application/pdf` gets the PDF limit. `text/html`, `application/xhtml+xml`, `text/plain` or an empty type get the HTML limit. Anything else raises `ReadError`. A `Content-Length` over the limit raises before reading.
  - **Body:** read with `aiter_raw()`, counting raw bytes against the limit. `Content-Encoding` must be a single value: identity, gzip or deflate (else `ReadError`). Decode with `zlib.decompressobj(wbits=31)` for gzip, or `zlib.decompressobj()` (zlib-wrapped deflate) falling back to `wbits=-15` (raw deflate) if the first chunk fails. Call `decompress(chunk, remaining + 1)`, where `remaining = limit - len(out)`; never pass 0.
  - **Refusals:** non-empty `unconsumed_tail`, which means the output passed the limit; a stream that ends without `decompressor.eof`; non-empty `unused_data`. Never call `flush()`.
- **Extraction** runs in a child process (E5), through `gateway/sisyphos_gateway/extract.py`.
  - **`main(argv)`:**
    - It first sets the limits with `resource.setrlimit`: AS 1536 MiB, CPU 10 s, NOFILE 32, CORE 0.
    - It then disables the network: `socket.socket`, `socket.create_connection` and `socket.getaddrinfo` raise `OSError("network disabled")`.
    - Only then does it import pypdf or trafilatura, read stdin, and print one JSON line: `{"title", "text", "published"}`, or `{"error": "<code>"}` with exit 1.
  - **PDF:** `pypdf.PdfReader(BytesIO(body))`. An encrypted PDF is an error. Extract the first 50 pages' text; the title comes from metadata.
  - **text/plain:** decode with `utf-8`, `errors="replace"`.
  - **HTML:** `trafilatura.extract(body, url=final_url, include_comments=False, include_tables=True, favor_precision=True, output_format="txt")`. `trafilatura.extract_metadata(body, default_url=final_url)` supplies the title and date.
  - **Output:** text stripped and cut to `MAX_SOURCE_CHARS` in the child.
  - **`reader.extract(kind, url, body)` (parent):**
    - It runs `asyncio.create_subprocess_exec(sys.executable, "-I", "-m", "sisyphos_gateway.extract", kind, url, stdin=PIPE, stdout=PIPE, stderr=DEVNULL, cwd="/", env={"PATH": "/usr/bin:/bin"})` under a module-level `asyncio.Semaphore(4)`.
    - It writes the body, reads at most 256 KiB of stdout, and kills and reaps the child on an 8 s timeout.
    - A non-zero exit, bad JSON or an `error` key raises `ReadError`. Fewer than `MIN_TEXT_CHARS` raises `ReadError`.
  - **Timeouts:** fetch and extraction have separate budgets: `PAGE_TIMEOUT_SECONDS` for the fetch, `EXTRACT_TIMEOUT_SECONDS = 8.0` for the child.
- **Never** call trafilatura's fetch functions or any other HTTP client.

- [ ] **Step 1: Write the failing tests** (`gateway/tests/test_reader.py`). Use a local `http.server.ThreadingHTTPServer` on 127.0.0.1 with routes for HTML, gzip HTML, a gzip bomb, a large body, a PDF, a redirect chain, a redirect to `http://127.0.0.1:<port>/...` and a `file:` redirect. Readers in the happy-path tests use `allow=lambda a: True, ports={server_port}`. Required tests:
  1. `public_address`:
     - False for `127.0.0.1`, `10.1.2.3`, `172.16.0.1`, `192.168.1.1`, `100.64.0.1`, `169.254.169.254`, `::1`, `fe80::1`, `fd00::1`, `224.0.0.1`, `239.255.255.250`, `ff02::1`, `ff0e::1`, `::ffff:127.0.0.1`, `0.0.0.0`, `240.0.0.1`, `2002:7f00:1::`, `2001::1`, `64:ff9b::7f00:1`.
     - True for `1.1.1.1`, `8.8.8.8` and `2606:4700:4700::1111`.
     - The resolver refuses `fe80::1%eth0`.
  2. With the **default** `allow` and an injected resolver mapping `evil.example` to `127.0.0.1`, reading `http://evil.example/` raises `ReadError` and no connection reaches the local server (count connections in the server).
  3. **A mixed answer is refused:** the resolver returns `[1.1.1.1, 127.0.0.1]` → `ReadError` without any connection.
  4. **DNS rebinding:** the resolver's first call returns 1.1.1.1 and later calls return 127.0.0.1. The policy allows only what the first answer checked, and the connection must go to an address from the same `resolve` call that was checked. Assert by recording the addresses passed to the inner backend: write a tiny fake inner backend that records `connect_tcp` arguments and raises `httpcore.ConnectError`.
  5. `test_the_guard_is_in_the_connection_path`: `Reader(allow=lambda a: False, ports={port})` on `http://127.0.0.1:<port>/page` raises `ReadError`, and the server saw no connection.
  6. **Ports and schemes:** `ftp://`, `file:///etc/passwd`, `http://user:pw@host/`, and a port outside `ports` all raise `ReadError` without connecting.
  7. **Redirects:**
     - Three redirects then 200 is read.
     - Four redirects raise.
     - A redirect to `file:///etc/passwd` raises.
     - A redirect to a disallowed port raises.
     - With the default `allow` and a resolver mapping `start.example` to 1.1.1.1 (unreachable is fine: assert the error happens at the redirect check, by redirecting from a local allowed server to `http://localhost:<port>/x` under a policy that allows only the first address), a redirect into loopback raises.
  8. **Size:**
     - HTML over 3 MiB raises: both a declared `Content-Length` and a chunked body without length.
     - A gzip body that decompresses to 50 MiB raises, and peak memory stays low. Assert that it raises within the size logic, for example by monkeypatching `MAX_HTML_BYTES` small and checking the decompressor was called with `max_length`.
  9. **Content types:** `image/png` raises. HTML and text are extracted. A generated PDF with text (use `pypdf` or a minimal handcrafted PDF) is extracted with its title.
  10. **Extraction:**
      - A real-looking article HTML of at least 1,000 chars of paragraphs gives `Page.text` containing the article text and not the nav/footer.
      - A page with fewer than 200 chars of text raises.
      - `text` is cut to `MAX_SOURCE_CHARS`.
  11. **Timeout:** a route that sleeps 2 s with `Reader(timeout=0.5)` raises `ReadError` within about 1 s.
  12. **Decoding edge cases:**
      - truncated gzip (cut in the middle) raises;
      - gzip followed by trailing garbage raises;
      - `Content-Encoding: gzip, gzip` raises;
      - `br` raises;
      - raw deflate and zlib deflate both decode.
  13. **Extractor isolation** (`extract.main` run as a real child through `reader.extract`):
      - in the child, `socket.create_connection(("127.0.0.1", port))` to a listening test socket fails (call a tiny test helper mode, `extract.py` kind `selftest-network`, that only tries the connection and reports, added for this test);
      - a child that sleeps (kind `selftest-sleep`) is killed after `EXTRACT_TIMEOUT_SECONDS` (monkeypatched to 1 s) and `ReadError` is raised;
      - both selftest kinds are refused unless the environment variable `SISYPHOS_EXTRACT_SELFTEST=1` is set, and the parent never sets it in production.
  14. **Keep-alive off:** two reads of the same origin open two connections (count them in the server).
- [ ] **Step 2:** Run them and see them fail.
- [ ] **Step 3:** Implement `reader.py` to the interface and notes above.
- [ ] **Step 4:** Run `tests/test_reader.py` three times, then the whole suite.
- [ ] **Step 5:** Commit: `gateway: guarded web page reader (SSRF-safe backend, bounded decoding, trafilatura/pypdf extraction)`.

### Task 2: SearXNG client

**Files:** Create `gateway/sisyphos_gateway/searxng.py`; Test `gateway/tests/test_searxng.py`.

```python
@dataclass(frozen=True)
class Hit:
    url: str
    title: str
    snippet: str
    published: str | None


def select_hits(results: list[dict], limit: int = 8, per_domain: int = 2) -> list[Hit]:
    """SearXNG's order, http(s) only, unique URLs (fragment removed), at most `per_domain` per host (www. ignored)."""


class SearxngClient:
    def __init__(self, base_url: str, *, transport=None, clock=time.monotonic, sleep=asyncio.sleep,
                 min_interval: float = 1.0, cache_seconds: float = 1200.0, cache_size: int = 256): ...
    async def search(self, query: str, language: str = "auto") -> list[Hit]: ...  # raises SearchError
    async def aclose(self) -> None: ...
```

- **`search` request:** `GET /search` with `q`, `format=json`, `language`, `safesearch=0`, timeout 10 s, `trust_env=False`.
- **Cache:** keyed by `(" ".join(query.lower().split()), language)`. A hit within `cache_seconds` returns without a request. Prune the oldest entries past `cache_size`.
- **Rate limit:** an `asyncio.Lock` held across the wait and the request start, so two concurrent queries are spaced by `min_interval`.
- **Errors:** a non-200 status, invalid JSON or a missing `results` list raises `SearchError`.
- **`select_hits`:**
  - `title` comes from `title`, `snippet` from `content`, and `published` from `publishedDate`, kept only if it is a str and cut to 10 characters (ISO date).
  - Skip entries without an http(s) `url`.

Tests (with `httpx.MockTransport`): the query parameters; cache hit with no second request and cache expiry with an injected clock; rate spacing (an injected `sleep` records the waits); the selection rules (duplicate URLs and fragments, a third result from one domain dropped, `www.` folding, the limit of 8, a non-http URL skipped); error cases. Commit: `gateway: SearXNG client with rate limit, cache and hit selection`.

### Task 3: WebSearch, source fitting and the run integration

**Files:** Modify `search.py`, `prompt.py`, `runs.py`, `config.py`, `api.py`; Test `gateway/tests/test_web_search.py` (plus updates to existing run tests only if their expectations about the order of `run.sources` change).

- **`search.WebSearch(searxng, reader, upstream, pages=4)`** implements `gather(text, history, model, on_stage) -> list[Source]`:
  1. Call `on_stage("searching", "Web'de aranıyor.")`.
  2. Get the query with `_query(text, history, model)`, following E6:
     - With no history, the query is `text[:300]`.
     - The rewrite payload carries `capabilities.quick_options(model)` merged into `{max_tokens: 256, temperature: 0}`. Consume `chat_stream` inside `contextlib.aclosing` and `asyncio.timeout(10)`, stopping at the first complete non-empty line or at 300 characters.
     - Otherwise send the last 4 answered messages (each cut to 500 characters, labelled `Kullanıcı:` / `Asistan:`) and the new message. The system prompt is `"Son kullanıcı mesajı için bağlamdan bağımsız, tek satırlık bir web arama sorgusu yaz. Yalnız sorguyu yaz."`.
     - Take the first non-empty line, stripped of quotes. Use it only if it is 2–300 characters long; otherwise fall back to `text[:300]`.
  3. Call `searxng.search(query)`. It may raise; the existing caller turns that into the "web olmadan" status.
  4. If there are no hits, call `on_stage("searching", "Web aramasında sonuç bulunamadı.")` and return `[]`.
  5. Call `on_stage("reading", f"{k} sayfa okunuyor.")`, then read the first `pages` hits in parallel. `_read` returns `Page | None` and never raises; it logs the `ReadError` at info level.
  6. Build the sources:
     - A page that was read gives `Source(n, title=page.title or hit.title, url=page.url, text=page.text, published=page.published or hit.published)` (E13).
     - A page that was not read but has a snippet gives `read_status="snippet"` with the snippet as its text.
     - A hit with neither is dropped.
     - Drop duplicates by final URL, then renumber the sources 1..n.
  7. If any are snippets, call `on_stage("reading", f"{u}/{k} sayfa okunamadı; arama özeti kullanıldı.")`.
- **`prompt.source_budget(user_text, attachments, budget_tokens=24_000, history_reserve=4_000) -> int`** is the tokens left for source blocks. That is the budget minus the system prompt with SOURCES_RULE (and DOCUMENTS_RULE when there are documents), the user text plus document blocks, the image allowance and the reserve.
- **`prompt.fit_sources(sources, available_tokens) -> list[Source]`** follows E7:
  - Charge each source's tag overhead (title, URL and date attributes) against its share.
  - Drop from the end while the equal share is below 200 tokens and more than one source is left.
  - Keep texts that fit their share whole; trim the others to the share; renumber.
- **`prompt._neutralise`** also removes model control tokens from source and document text and attributes (E13): `re.sub(r"<\|[^|<>]{1,40}\|>", "", text)` and `<think>` / `</think>`, case-insensitive. Add a test.
- **Logging (E12):** in `api.create_app` (or the gateway's logging setup), set `logging.getLogger("httpx")` and `logging.getLogger("httpcore")` to WARNING. `WebSearch` logs only lengths, counts, durations and error types at INFO.
- **`models.Capabilities`** gains `quick: dict[str, dict]` loaded from `models.<name>.quick` in `capabilities.yaml` (a mapping, validated as JSON-able), with `quick_options(name) -> dict` (a deep copy, `{}` if absent).
  - Update `gateway/capabilities.yaml`: `muse-fast: {quick: {chat_template_kwargs: {reasoning_effort: low}}}`, and `qwen3.8-27b` gains `quick: {chat_template_kwargs: {enable_thinking: false}}`.
  - `WebSearch` receives the `Capabilities` object.
- **`runs.py`** changes:
  - `_gather_sources` returns sources without storing or publishing them.
  - In `_execute`, after building `attachments`: if there are sources, call `sources = fit_sources(sources, source_budget(user["text"], attachments))`.
  - Then `messages = build_messages(...)`.
  - Only after that succeeds, and if sources are left, call `_publish_sources(run, sources)`, which holds the existing `update_message` and `run.sources` code. Then generate.
- **`config.Settings.searxng_url: str | None = None`** comes from `SISYPHOS_SEARXNG`.
- **`api.create_app`:**
  - When `search` is None and `settings.searxng_url` is set, build `WebSearch(SearxngClient(settings.searxng_url), Reader(), <the app's upstream client>)`. Read `create_app` to find the upstream client it already creates.
  - Close the SearXNG client and the reader in the app's shutdown path, next to the upstream client.
- **Tests** (`test_web_search.py`) use a fake SearXNG (`httpx.MockTransport`), a fake reader object, and `FakeUpstream` for the rewrite. They check:
  - a first message searches with the raw text and makes no rewrite request (count the chat requests in `FakeUpstream`);
  - with history, the rewrite payload has `max_tokens == 256` (E6) and `chat_template_kwargs == {"enable_thinking": False}`, and its answer becomes the query;
  - a rewrite failure, a timeout (a fake upstream that stalls; monkeypatch the 10 s to 0.5 s) or an overlong rewrite falls back to the raw text;
  - the rewrite stops reading at the first line: a fake upstream that streams `"query one\nmore text..."` slowly is closed after the first line, and the request is not read to the end;
  - muse-fast's rewrite payload carries `chat_template_kwargs == {"reasoning_effort": "low"}`, and an unknown model's carries none;
  - a redirected read keeps the final URL, and duplicates by final URL collapse;
  - unread pages become snippet sources, the stage messages are as specified, and numbering is 1..n;
  - `fit_sources` keeps everything when it fits, trims texts proportionally, drops from the end below 200 tokens, and renumbers;
  - an end-to-end run through `create_app(..., search=WebSearch(...))` with a long user text and four 12,000-character sources finishes `done`, and `run.sources` lists exactly the sources whose `[n]` blocks are in the prompt the fake upstream received;
  - `create_app` with `searxng_url` set uses `WebSearch`, and uses `NullSearch` without it.

  Run the whole suite. Commit: `gateway: web search (query rewrite, SearXNG, guarded reading) with budgeted sources`.

### Task 4: Dependencies, deploy files

**Files:** `gateway/requirements.lock` (run `deploy/make-lock.sh`), `deploy/install-searxng.sh` (new, 0755), `deploy/systemd/sisyphos-gateway.service`, `gateway/tests/test_deploy.py`.

- Regenerate the lock with `deploy/make-lock.sh` after Task 1 installed trafilatura. Then verify it the way P1b did: a throwaway venv, `--only-binary=:all: --require-hashes`, `pip check`, and an import of `sisyphos_gateway.reader`.
- **`deploy/install-searxng.sh`** (root, idempotent, `set -euo pipefail`, `umask 022`, `cd /`, everything inside `main`, last line `main "$@"; exit $?`):
  - **Constants:** `IMAGE=searxng/searxng@sha256:2b47da01dfc34514f5ccd2f1e20e0577393ab357647e1aeeef3154b8b34275e7`, `NAME=sisyphos-searxng`, `DIR=/etc/sisyphos/searxng`, `PORT=127.0.0.1:8890`.
  - **Secret:** keep the existing `secret_key` from `$DIR/settings.yml` if present (`grep -oE` a 64-hex value), else generate one with `openssl rand -hex 32`.
  - **Directory:** `install -d -o root -g 977 -m 0750 "$DIR"`.
  - **Settings:** write `$DIR/settings.yml.new` under `umask 077`, then `chown root:977` and `chmod 0640`, then move it into place. Contents:

    ```yaml
    use_default_settings:
      engines:
        keep_only: [duckduckgo, bing, startpage]
    general:
      instance_name: sisyphos
      contact_url: "https://github.com/ikaganacar1/sisyphos"
    server:
      secret_key: "<secret>"
      limiter: false
      image_proxy: false
    search:
      formats: [html, json]
      safe_search: 0
    outgoing:
      request_timeout: 4.0
    ```
  - **Container:**
    - `docker pull "$IMAGE"`.
    - The run arguments are one bash array `RUN_ARGS=(--restart unless-stopped -p "$PORT:8080" --user 977:977 -e FORCE_OWNERSHIP=false --cap-drop ALL --security-opt no-new-privileges -v "$DIR:/etc/searxng:ro" "$IMAGE")`.
    - Compute `want = sha256(settings.yml + printf '%s\n' "${RUN_ARGS[@]}")`.
    - If a container `$NAME` exists, is running, and has the label `sisyphos.want` equal to `want`, do nothing.
    - Otherwise run `docker rm -f "$NAME"`, then `docker run -d --name "$NAME" --label sisyphos.want="$want" "${RUN_ARGS[@]}"`.
  - **Health check:**
    - For up to 60 s, poll `curl -fsS "http://$PORT/search?q=test&format=json"` and pipe it to `python3 -c` to check that the JSON has a `results` list.
    - Print `unresponsive_engines`, so the run shows them.
    - On failure, print `docker logs --tail 50 "$NAME"` and exit non-zero.
- **Unit:** add `Environment=SISYPHOS_SEARXNG=http://127.0.0.1:8890`.
- **`test_deploy.py` additions:**
  - the gateway unit has the SearXNG environment line;
  - `install-searxng.sh` passes `bash -n`, pins the image by digest (`@sha256:` with 64 hex), publishes only on `127.0.0.1:`, sets `no-new-privileges`, `--cap-drop ALL`, `--user 977:977`, `FORCE_OWNERSHIP=false`, mounts the config `:ro`, `keep_only` is exactly the three engines, `limiter: false`, `json` is in the formats, writes settings under `umask 077` with mode 0640, and its last non-empty line is `main "$@"; exit $?`.

  Commit: `deploy: SearXNG install script, gateway SearXNG setting, lock with trafilatura`.

### Task 5: Review

- [ ] A Sonnet reviewer (read-only, probes in the scratchpad only) checks Tasks 1–4 against this plan and hunts SSRF bypasses: redirect edge cases, IPv6 forms, `0.0.0.0`, decimal/octal IP literals (`http://2130706433/`, `http://0177.0.0.1/`), DNS answers mixing families, `Location` with whitespace or backslashes, proxies, decompression, the `_pool` replacement, and whether trafilatura or pypdf can be made to fetch anything.
- [ ] Astra (read-only Codex fork): an SSRF and prompt-injection review of `reader.py`, `search.py` and the source rendering.
- [ ] Apply the accepted findings with a fixer subagent and record them under "Amendments".

### Task 6: Live (root and GPU allowed tonight)

- [ ] Run `sudo deploy/install-searxng.sh`. Verify that `curl 127.0.0.1:8890/search?q=...&format=json` works, that `ss -ltn` shows 8890 only on 127.0.0.1, and that the container restarts after `docker restart`.
- [ ] Reinstall the gateway: `sudo deploy/install-gateway.sh <sha>` with the P2 commit. Then `systemctl restart sisyphos-gateway`, and check that the gateway's environment has `SISYPHOS_SEARXNG`.
- [ ] Use the smoke device certificate over the public edge (mTLS):
  - send a `web: true` message in a new conversation ("Python 3.14'te neler yeni?") and a follow-up ("peki 3.13 ile farkı ne?");
  - check `run.status` `searching` → `reading` → `generating`, a `run.sources` with 1–4 sources, and `[n]` citations in the answer. To see the rewritten query, temporarily raise the `sisyphos_gateway.search` logger to DEBUG with a drop-in, then remove the drop-in (E12);
  - do a Turkish news query.
- [ ] Record timings: search time, read time, time to the first token.

### Task 7: Docs

- [ ] Spec §7: the engine measurement, E2–E7, and the deploy (§13). Plan amendments. Update the memory and project notes.

---

## Review history

- **2026-12-22, Astra (read-only), before implementation:** architecture approved, "Önce şunlar: 1, 2, 3, 4 ve 6". All 14 findings are folded into this version:
  - address policy: E3;
  - isolated extraction: E5;
  - model-specific rewrite options and a bounded rewrite: E6;
  - no keep-alive and ports checked in the backend: Task 1;
  - decoding checks: E4;
  - prompt-injection notes and the final URL: E13;
  - fitting and publish order: E7;
  - SearXNG permissions and fingerprint: E10;
  - no query logging: E12;
  - engine-diversity wording: E1;
  - `SearchResult`: E14.

- **2026-12-22, after implementation:** Sonnet review found no CRITICAL issue and no SSRF bypass. Astra (read-only) found none either, and asked first for OS-level isolation of the extractor, bounded cleanup of the child, and that policy-refused URLs never reach the phone. All accepted findings were fixed in three parallel batches (A: reader, B: search, C: deploy); a Sonnet re-review then found two more (rollback after a failed `docker run`, Muse's `<atem:…>` tool-call tags), fixed in `0fa6a2e`, and behavioural tests for the install script were added (`ccfdb49`).

## Amendments (as built)

- **A-E1 engines (measured live 2026-12-22):** **duckduckgo, yahoo, yandex.** On five natural-language questions (Turkish and English), yahoo and yandex returned the right pages even for the raw question. Bing matched Turkish filler words ("bu", "hafta") and returned bubilet.com.tr, bu.edu, buders.com for an economy-news question; startpage now needs a proof-of-work CAPTCHA (inactive in the image); google and qwant answered "access denied"; mojeek, brave and presearch returned nothing. duckduckgo gives CAPTCHA after bursts of queries and is suspended by SearXNG for a while, so it is kept as the third engine, not relied on. Queries now go to Yahoo and Yandex as well.
- **A-E5 extractor isolation:** on x86_64 the child installs a seccomp-BPF filter (after the rlimits, before any parser import) that returns EPERM for `socket`, `socketpair`, `io_uring_setup`, `ptrace`, `process_vm_readv`, `process_vm_writev` and `pidfd_getfd`, refuses x32 numbers and kills on a wrong arch. A `prctl` failure exits with `sandbox_failed` (fail closed). The jump offsets are computed from the deny list. The Python socket patch stays as a second layer. Cleanup after a kill is bounded (2 s drain, 2 s reap).
- **A-E6 rewrite:** the first message is rewritten too when the model is already loaded; the system prompt carries today's date ("Bugünün tarihi: 22 Aralık 2026") and asks for keywords, with relative times turned into dates. A cold model is never loaded for a rewrite: the search uses the user's text (first message) or the new text followed by the previous user message, cut to 300 characters.
- **A-E7 fitting:** the 200-token minimum applies to every share, the last source included; wide characters (≥ U+2E80) count one token each.
- **A-E13 hygiene:** policy-refused URLs (`PolicyError`) are dropped entirely, never shown as a snippet; the domain cap is applied again on final URLs; control tokens of both local chat templates are stripped, including Muse's `<atem:function_calls>`, `<atem:invoke>` and `<atem:parameter>`.
- **A-deploy:** the SearXNG container runs with `--memory 1g --pids-limit 256` and rotated logs; the install script keeps the old container and settings until the new one answers, rolls back otherwise, and recovers leftovers of an interrupted run. `install-gateway.sh` smoke-tests the extractor. The gateway unit denies private, CGNAT and link-local ranges (`IPAddressDeny=`); loopback (panel, SearXNG, 127.0.0.53) stays allowed.

## Self-review

- **Spec coverage:**
  - §7.1 steps 1–5 → Tasks 1–3 (failure → existing status path).
  - §7.2 → E1, E8, E9, Task 4.
  - §7.3 → E2–E4, Task 1 tests 2–7.
  - Astra's P2 notes → E6, E7.
- **Placeholders:** none. Where this plan gives an interface rather than full code (Tasks 1–3), the notes and tests fix the behaviour, and Task 5 re-checks it.
- **Names:**
  - `Reader.read`, `Page`, `ReadError` and `public_address` (Task 1) are used in Task 3.
  - `SearxngClient.search`, `Hit` and `SearchError` (Task 2) are used in Task 3.
  - `fit_sources` and `source_budget` (Task 3) are used in `runs.py`.
