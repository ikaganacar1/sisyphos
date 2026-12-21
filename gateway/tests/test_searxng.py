import asyncio
import logging

import httpx
import pytest

from sisyphos_gateway.searxng import Hit, SearchError, SearxngClient, select_hits


class Clock:
    def __init__(self):
        self.now = 1000.0
        self.waits = []

    def __call__(self):
        return self.now

    async def sleep(self, seconds):
        self.waits.append(seconds)
        self.now += seconds


def make_client(handler, clock=None, **options):
    clock = clock or Clock()
    client = SearxngClient("http://searx.test", transport=httpx.MockTransport(handler), clock=clock,
                           sleep=clock.sleep, **options)
    return client, clock


def answer(results):
    return httpx.Response(200, json={"results": results})


def result(url, **extra):
    return {"url": url, "title": "t " + url, "content": "c", **extra}


def test_the_request_carries_the_documented_parameters():
    seen = []

    def handler(request):
        seen.append(request)
        return answer([result("https://a.example/x", publishedDate="2026-12-01T10:00:00")])

    async def run():
        client, _ = make_client(handler)
        hits = await client.search("Hava  durumu", "tr")
        await client.aclose()
        return hits

    hits = asyncio.run(run())
    request = seen[0]
    assert request.url.path == "/search"
    assert dict(request.url.params) == {"q": "Hava  durumu", "format": "json", "language": "tr", "safesearch": "0"}
    assert hits == [Hit("https://a.example/x", "t https://a.example/x", "c", "2026-12-01")]


def test_a_repeated_query_is_served_from_the_cache_until_it_expires():
    calls = []

    def handler(request):
        calls.append(request)
        return answer([result("https://a.example/x")])

    async def run():
        client, clock = make_client(handler)
        await client.search("Hello World")
        await client.search("  hello   world ")  # normalised to the same key
        assert len(calls) == 1
        await client.search("hello world", "tr")  # another language is another key
        assert len(calls) == 2
        clock.now += 1197
        await client.search("hello world")
        assert len(calls) == 2
        clock.now += 3
        await client.search("hello world")
        assert len(calls) == 3
        await client.aclose()

    asyncio.run(run())


def test_the_cache_drops_the_oldest_entries():
    calls = []

    def handler(request):
        calls.append(request.url.params["q"])
        return answer([result("https://a.example/x")])

    async def run():
        client, _ = make_client(handler, cache_size=2)
        for query in ("a", "b", "c"):
            await client.search(query)
        await client.search("c")
        await client.search("a")  # was pruned
        await client.aclose()

    asyncio.run(run())
    assert calls == ["a", "b", "c", "a"]


def test_requests_are_spaced_by_the_minimum_interval():
    def handler(request):
        return answer([])

    async def run():
        client, clock = make_client(handler)
        await asyncio.gather(client.search("one"), client.search("two"), client.search("three"))
        await client.aclose()
        return clock

    clock = asyncio.run(run())
    assert clock.waits == [1.0, 1.0]


def test_no_wait_when_enough_time_has_passed():
    def handler(request):
        return answer([])

    async def run():
        client, clock = make_client(handler)
        await client.search("one")
        clock.now += 5
        await client.search("two")
        await client.aclose()
        return clock

    assert asyncio.run(run()).waits == []


def test_selection_keeps_the_order_and_drops_duplicates_and_fragments():
    hits = select_hits([result("https://a.example/1#top"), result("https://a.example/1"),
                        result("https://b.example/2"), result("https://a.example/3")])
    assert [hit.url for hit in hits] == ["https://a.example/1", "https://b.example/2", "https://a.example/3"]


def test_a_third_result_from_one_domain_is_dropped_and_www_is_folded():
    hits = select_hits([result("https://www.a.example/1"), result("https://a.example/2"),
                        result("https://WWW.A.example/3"), result("https://b.example/1")])
    assert [hit.url for hit in hits] == ["https://www.a.example/1", "https://a.example/2", "https://b.example/1"]


def test_the_limit_is_eight():
    hits = select_hits([result(f"https://h{n}.example/") for n in range(12)])
    assert len(hits) == 8 and hits[0].url == "https://h0.example/"


def test_non_http_and_malformed_entries_are_skipped():
    hits = select_hits([result("ftp://a.example/x"), result("javascript:alert(1)"), {"title": "no url"},
                        {"url": 5}, "text", result("http:///go/v1/x"), result("http://ok.example/")])
    assert [hit.url for hit in hits] == ["http://ok.example/"]


def test_fields_default_safely_and_the_date_is_cut():
    hits = select_hits([{"url": "https://a.example/", "title": None, "content": 3, "publishedDate": "2026-12-01T10:11"},
                        {"url": "https://b.example/", "publishedDate": 20261201},
                        {"url": "https://c.example/", "publishedDate": None}])
    assert [(hit.title, hit.snippet, hit.published) for hit in hits] == [
        ("", "", "2026-12-01"), ("", "", None), ("", "", None)]


@pytest.mark.parametrize("response", [
    httpx.Response(500, text="boom"),
    httpx.Response(200, text="not json"),
    httpx.Response(200, json={"nope": []}),
    httpx.Response(200, json={"results": "x"}),
    httpx.Response(200, json=[1, 2]),
])
def test_bad_answers_raise_search_error_and_are_not_cached(response):
    calls = []

    def handler(request):
        calls.append(request)
        return response

    async def run():
        client, _ = make_client(handler)
        for _ in range(2):
            with pytest.raises(SearchError):
                await client.search("q")
        await client.aclose()

    asyncio.run(run())
    assert len(calls) == 2


def test_a_transport_error_raises_search_error_without_the_query():
    def handler(request):
        raise httpx.ConnectError("refused for secret-query")

    async def run():
        client, _ = make_client(handler)
        with pytest.raises(SearchError) as caught:
            await client.search("secret-query")
        await client.aclose()
        return caught.value

    error = asyncio.run(run())
    assert "secret-query" not in str(error)


def test_the_query_is_not_logged_at_info(caplog):
    def handler(request):
        return answer([result("https://a.example/")])

    async def run():
        client, _ = make_client(handler)
        await client.search("private-words")
        await client.search("private-words")
        await client.aclose()

    logging.getLogger("httpx").setLevel(logging.WARNING)  # the app does the same (plan E12); httpx logs URLs at INFO
    with caplog.at_level("INFO"):
        asyncio.run(run())
    assert "private-words" not in caplog.text and "searxng" in caplog.text


def test_an_empty_hit_list_is_never_cached():
    calls = []

    def handler(request):
        calls.append(request)
        return answer([] if len(calls) == 1 else [result("https://a.example/x")])

    async def run():
        client, _ = make_client(handler)
        assert await client.search("q") == []
        assert len(await client.search("q")) == 1
        await client.search("q")
        await client.aclose()

    asyncio.run(run())
    assert len(calls) == 2


def test_a_response_above_2_mib_is_refused_and_not_cached():
    big = b'{"results": [], "pad": "' + b"x" * (2 * 1024 * 1024) + b'"}'
    calls = []

    def handler(request):
        calls.append(request)
        return httpx.Response(200, content=big)

    async def run():
        client, _ = make_client(handler)
        for _ in range(2):
            with pytest.raises(SearchError):
                await client.search("q")
        await client.aclose()

    asyncio.run(run())
    assert len(calls) == 2


def test_a_response_just_under_the_limit_is_accepted():
    head = b'{"results": [{"url": "https://a.example/", "title": "t"}], "pad": "'
    body = head + b"x" * (2 * 1024 * 1024 - 200) + b'"}'

    async def run():
        client, _ = make_client(lambda request: httpx.Response(200, content=body))
        hits = await client.search("q")
        await client.aclose()
        return hits

    assert [h.url for h in asyncio.run(run())] == ["https://a.example/"]


def test_a_bad_item_never_breaks_the_selection_and_fields_are_cleaned():
    hits = select_hits([
        {"url": "https://a.example/\x00bad", "title": "x"},
        {"url": "https://" + "h" * 3000 + ".example/"},
        {"url": "https://b.example/" + "p" * 2100},
        {"url": "https://[::1/"},
        {"url": "https:///nohost"},
        {"url": "https://ok.example/", "title": "a\u202eb\x07c\r\nd\te" + "t" * 400,
         "content": "line1\n\nline2\u200b" + "s" * 1200},
    ])
    assert [h.url for h in hits] == ["https://ok.example/"]
    assert hits[0].title.startswith("abc d e") and len(hits[0].title) == 300 and "\n" not in hits[0].title
    assert hits[0].snippet.startswith("line1 line2s") and len(hits[0].snippet) == 1000


def test_a_url_of_exactly_2048_characters_is_kept():
    url = "https://a.example/" + "p" * (2048 - len("https://a.example/"))
    assert [h.url for h in select_hits([{"url": url}])] == [url]
