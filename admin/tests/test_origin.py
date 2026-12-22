import pytest

PATH = "/v1/chat/completions"
BODY = {"model": "alpha", "messages": []}


def upstream_hits(fake):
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
    assert not panel.fake.requests


def test_no_origin_is_forwarded_as_before(panel):
    response = panel.post(PATH, json=BODY)
    assert response.status_code == 200
    # Byte for byte as today: the upstream header is passed through.
    assert response.headers["access-control-allow-origin"] == "*"
    assert len(upstream_hits(panel.fake)) == 1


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
