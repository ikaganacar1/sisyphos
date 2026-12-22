import pytest


@pytest.mark.parametrize("host", ["evil{.test", "evil}.test", 'ev"il.test', "ev`il.test", "evil.test", "panel.test.evil.test",
                                  "a b", "", "panel.test:abc", "[::1", "[::2]:11435", "panel.test:11435:1"])
def test_unknown_or_unparsable_host_is_refused(panel, host):
    response = panel.get("/api/config", headers={"Host": host})
    assert response.status_code == 403


@pytest.mark.parametrize("host", ["panel.test", "panel.test:11435", "PANEL.TEST.", "localhost:11435", "127.0.0.1:11435",
                                  "[::1]:11435", "[::1]"])
def test_panel_hosts_are_accepted(panel, host):
    assert panel.get("/api/config", headers={"Host": host}).status_code == 200


def test_unknown_host_cannot_write(panel):
    response = panel.put("/api/config", headers={"Host": "x{y", "X-Llama-Swap-Admin": "1"},
                         json={"revision": "x", "action": "globals", "payload": {}})
    assert response.status_code == 403


def test_inference_paths_do_not_check_the_host(panel):
    assert panel.get("/v1/models", headers={"Host": "anything.example"}).status_code == 200
