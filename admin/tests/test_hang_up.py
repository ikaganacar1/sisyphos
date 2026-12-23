"""A caller that hangs up before the answer starts must not keep the model busy."""

import json
import threading

import httpx
import pytest

from conftest import fake

CHAT = {"content": json.dumps({"model": "alpha", "messages": []}), "headers": {"Content-Type": "application/json"}}
POOL = {"content": json.dumps({"model": "alpha-pool", "messages": []}), "headers": {"Content-Type": "application/json"}}
AUDIO = {"files": {"file": ("a.wav", b"\0" * 300_000)}, "data": {"model": "alpha"}}


@pytest.mark.parametrize("path, request_parts", [
    ("/v1/chat/completions", CHAT), ("/v1/chat/completions", POOL), ("/v1/audio/transcriptions", AUDIO),
])
def test_the_model_is_told_when_the_caller_hangs_up_before_the_headers(served_panel, path, request_parts):
    fake.hold = True
    with pytest.raises(httpx.ReadTimeout):
        httpx.post(served_panel + path, timeout=0.5, **request_parts)
    assert fake.left.wait(3)
    fake.hold = False
    for _ in range(2):  # the slot of the pool is free again as well
        assert httpx.post(served_panel + path, timeout=5, **request_parts).json()["ok"] is True


def test_a_caller_that_waits_gets_its_answer(served_panel):
    fake.hold = True
    threading.Timer(0.5, setattr, (fake, "hold", False)).start()
    answer = httpx.post(served_panel + "/v1/chat/completions", timeout=5, **CHAT)
    assert answer.status_code == 200 and answer.json()["ok"] is True and not fake.left.is_set()
    assert [body for _, path, _, body in fake.requests if path == "/v1/chat/completions"] == [CHAT["content"].encode()]
