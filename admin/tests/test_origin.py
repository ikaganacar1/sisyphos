import pytest

PATH = "/v1/chat/completions"
BODY = {"model": "alpha", "messages": []}


def upstream_hits(fake):
    """What was forwarded. The panel's own sampling asks the router for its activity at any moment; that is not it."""
    return [row for row in fake.requests if row[1] == PATH]


@pytest.mark.parametrize("origin", ["https://evil.example", "null", "http://evil.example:11435",
                                    "http://localhost.evil.example", "garbage"])
def test_foreign_origin_is_refused_before_upstream(panel, origin):
    response = panel.post(PATH, json=BODY, headers={"Origin": origin})
    assert response.status_code == 403
    assert "access-control-allow-origin" not in response.headers
    assert not upstream_hits(panel.fake)


def test_foreign_preflight_is_refused(panel):
    response = panel.options(PATH, headers={"Origin": "https://evil.example",
                                            "Access-Control-Request-Method": "POST"})
    assert response.status_code == 403
    assert "access-control-allow-origin" not in response.headers
    assert not upstream_hits(panel.fake)


def test_no_origin_is_forwarded_as_before(panel):
    # A chat request like AURA's: physical model name, odd spacing, no Origin.
    body = b'{"model":  "alpha", "messages": [{"role":"user","content":"h\xc3\xa9llo  "}],\n "temperature":0.70,"stream":false}'
    sent = {"Authorization": "Bearer token-1", "Content-Type": "application/json", "Accept": "text/event-stream"}
    response = panel.post(PATH, content=body, headers={**sent, "Cookie": "a=b"})
    assert response.status_code == 200
    # The upstream answer's header is passed through untouched.
    assert response.headers["access-control-allow-origin"] == "*"
    (hit,) = upstream_hits(panel.fake)
    _, _, received, received_body = hit
    assert received_body == body
    for name, value in sent.items():
        assert received[name.lower()] == value
    assert "origin" not in received and "cookie" not in received and "sec-fetch-site" not in received


def test_options_without_origin_goes_upstream(panel):
    response = panel.options(PATH, headers={"Access-Control-Request-Method": "POST"})
    assert response.status_code == 200
    assert [row[0] for row in upstream_hits(panel.fake)] == ["OPTIONS"]


def test_allowed_origin_preflight_is_answered_by_the_panel(panel):
    request = {"Origin": "http://panel.test:11435", "Access-Control-Request-Method": "POST",
               "Access-Control-Request-Headers": "content-type, authorization, x-custom"}
    response = panel.options(PATH, headers=request)
    assert response.status_code == 204
    assert not upstream_hits(panel.fake)
    headers = response.headers
    assert headers["access-control-allow-origin"] == "http://panel.test:11435"
    assert "POST" in headers["access-control-allow-methods"]
    assert headers["access-control-allow-headers"] == "content-type, authorization, x-custom"
    assert int(headers["access-control-max-age"]) > 0
    assert "origin" in headers["vary"].lower()


def test_preflight_of_a_listed_origin_and_of_a_foreign_one(panel, monkeypatch):
    monkeypatch.setattr(panel.module, "ALLOWED_ORIGINS", {"https://tools.example"})
    ask = {"Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "content-type"}
    ok = panel.options(PATH, headers={**ask, "Origin": "https://tools.example"})
    assert ok.status_code == 204 and ok.headers["access-control-allow-origin"] == "https://tools.example"
    assert panel.options(PATH, headers={**ask, "Origin": "https://evil.example"}).status_code == 403
    assert not upstream_hits(panel.fake)


def test_preflight_does_not_echo_junk_headers(panel):
    response = panel.options(PATH, headers={"Origin": "http://panel.test:11435", "Access-Control-Request-Method": "POST",
                                            "Access-Control-Request-Headers": "ok, bad header{, x-y"})
    assert response.headers["access-control-allow-headers"] == "ok, x-y"


@pytest.mark.parametrize("origin", ["http://panel.test:11435", "http://localhost:11435", "http://127.0.0.1:3000",
                                    "http://[::1]:11435"])
def test_panel_host_origin_is_allowed(panel, origin):
    response = panel.post(PATH, json=BODY, headers={"Origin": origin})
    assert response.status_code == 200
    assert response.headers["access-control-allow-origin"] == origin
    assert "origin" in response.headers["vary"].lower()
    assert len(upstream_hits(panel.fake)) == 1


def test_listed_origin_is_allowed(panel, monkeypatch):
    monkeypatch.setattr(panel.module, "ALLOWED_ORIGINS", {"https://tools.example"})
    ok = panel.post(PATH, json=BODY, headers={"Origin": "https://tools.example"})
    assert ok.status_code == 200
    assert ok.headers["access-control-allow-origin"] == "https://tools.example"
    assert panel.post(PATH, json=BODY, headers={"Origin": "https://other.example"}).status_code == 403


def test_allowed_origins_parsing(monkeypatch):
    import app
    assert app.parse_origins(" https://A.example/ , ,http://b.example:81 ") == {"https://a.example", "http://b.example:81"}
    assert app.parse_origins("") == set()


@pytest.mark.parametrize("site,status", [("cross-site", 403), ("same-origin", 200), ("same-site", 200),
                                         ("none", 200)])
def test_fetch_metadata_without_origin(panel, site, status):
    response = panel.get("/v1/models", headers={"Sec-Fetch-Site": site})
    assert response.status_code == status


def test_listed_origin_passes_even_when_cross_site(panel, monkeypatch):
    monkeypatch.setattr(panel.module, "ALLOWED_ORIGINS", {"https://tools.example"})
    response = panel.post(PATH, json=BODY, headers={"Origin": "https://tools.example", "Sec-Fetch-Site": "cross-site"})
    assert response.status_code == 200


def test_panel_pages_are_not_affected(panel):
    assert panel.get("/api/config", headers={"Origin": "https://evil.example"}).status_code == 200
