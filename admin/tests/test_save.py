import fcntl
import threading
import time

from conftest import CONFIG_TEXT


def revision(panel):
    return panel.get("/api/config").json()["revision"]


def put(panel, action="globals", payload=None, **extra):
    payload = payload or {"ttl": 120, "healthCheckTimeout": 300}
    return panel.put("/api/config", headers={"X-Llama-Swap-Admin": "1"},
                     json={"revision": revision(panel), "action": action, "payload": payload, **extra})


def test_impact_counts_loaded_models_and_running_requests(panel):
    panel.fake.running = [{"model": "alpha", "state": "ready"}, {"model": "beta", "state": "starting"}]
    panel.fake.inflight = [{"id": "1"}, {"id": "2"}, {"id": "3"}]
    assert panel.get("/api/config/impact").json() == {"loaded": 2, "inflight": 3, "known": True}


def test_impact_is_quiet_when_nothing_runs(panel):
    assert panel.get("/api/config/impact").json() == {"loaded": 0, "inflight": 0, "known": True}


def test_save_returns_once_the_reload_is_visible(panel):
    panel.fake.reload_delay = 0.3
    started = time.monotonic()
    response = put(panel)
    assert response.status_code == 200
    assert response.json()["reloaded"] is True
    assert time.monotonic() - started >= 0.3
    assert response.json()["ttl"] == 120


def test_save_gives_up_waiting_and_says_so(panel, monkeypatch):
    monkeypatch.setattr(panel.module, "RELOAD_WAIT", 0.6)
    panel.fake.reloads = False
    started = time.monotonic()
    response = put(panel)
    assert response.status_code == 200
    assert response.json()["reloaded"] is False
    assert 0.5 <= time.monotonic() - started < 3


def test_save_without_a_change_does_not_wait(panel):
    panel.fake.reloads = False
    response = put(panel, "globals", {"ttl": 300, "healthCheckTimeout": 300})
    assert response.status_code == 200
    assert response.json()["reloaded"] is None


def test_waiting_holds_neither_the_lock_nor_the_event_loop(panel):
    panel.fake.reload_delay = 1.5
    result = {}
    worker = threading.Thread(target=lambda: result.update(response=put(panel)))
    worker.start()
    time.sleep(0.6)
    # Mid-wait: a read answers at once and the config lock is free.
    started = time.monotonic()
    assert panel.get("/api/overview").status_code == 200
    assert time.monotonic() - started < 0.5
    with (panel.module.CONFIG.parent / ".admin.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    worker.join(10)
    assert result["response"].json()["reloaded"] is True


def test_an_error_answer_instead_of_the_event_stream_is_not_a_reload(panel):
    """The error body ends at once and /running answers, which looked like a finished reload."""
    panel.fake.events_status = 502
    response = put(panel)
    assert response.status_code == 200 and response.json()["ttl"] == 120  # saved
    assert response.json()["reloaded"] is False
