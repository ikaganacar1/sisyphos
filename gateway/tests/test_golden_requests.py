"""Runs without tools send the panel exactly the bytes they sent before P4a (plan P4a T15).

The goldens were written on the base commit 6448d5f, before any P4a change. Rewrite them only on purpose:
SISYPHOS_WRITE_GOLDEN=1 python -m pytest tests/test_golden_requests.py
"""

import os
from datetime import date
from pathlib import Path

import pytest

from sisyphos_gateway import prompt
from sisyphos_gateway.search import WebSearch
from tests.helpers import new_conversation, wait_run
from tests.test_web_search import FakeReader, FakeSearxng, hit

GOLDEN = Path(__file__).parent / "golden"
WRITE = os.environ.get("SISYPHOS_WRITE_GOLDEN") == "1"
TODAY = date(2026, 12, 22)
TEXTS = ["Pilim kaç?", "Peki saat kaç?"]
VARIANTS = pytest.mark.parametrize("extra", [{}, {"tools": False}], ids=["no-key", "tools-false"])


class FixedDate(date):
    @classmethod
    def today(cls):
        return TODAY


@pytest.fixture(autouse=True)
def fixed_today(monkeypatch):
    monkeypatch.setattr(prompt, "date", FixedDate)


def check(name: str, body: bytes) -> None:
    path = GOLDEN / f"{name}.json"
    if WRITE:
        GOLDEN.mkdir(exist_ok=True)
        path.write_bytes(body)
    assert path.exists(), f"missing golden {path.name}: write it on the base commit"
    assert body == path.read_bytes()


def post(client, headers, conversation_id, n, **extra):
    payload = {"client_msg_id": f"golden-{n:04d}", "text": TEXTS[n], **extra}
    response = client.post(f"/api/v1/conversations/{conversation_id}/messages", json=payload, headers=headers)
    assert response.status_code == 202, response.text
    run = wait_run(client, headers, response.json()["run_id"])
    assert run["state"] == "done", run


def golden_search(ctx):
    return WebSearch(FakeSearxng([hit(1)]), FakeReader(), ctx.runs._upstream, ctx.catalog.capabilities,
                     today=lambda: TODAY)


@VARIANTS
def test_plain_requests_are_byte_identical(client, device, fake, extra):
    conversation = new_conversation(client, device["headers"])
    post(client, device["headers"], conversation["id"], 0, **extra)
    check("plain_first", fake.raw_requests[-1])
    post(client, device["headers"], conversation["id"], 1, **extra)
    check("plain_history", fake.raw_requests[-1])


@VARIANTS
def test_web_requests_are_byte_identical(client, device, fake, ctx, extra):
    ctx.runs._search = golden_search(ctx)
    conversation = new_conversation(client, device["headers"])
    post(client, device["headers"], conversation["id"], 0, web=True, **extra)
    rewrite, final = fake.raw_requests[-2:]
    check("web_rewrite", rewrite)
    check("web_final", final)


def test_tools_on_a_model_without_tools_is_byte_identical(client, device, fake):
    conversation = new_conversation(client, device["headers"])
    post(client, device["headers"], conversation["id"], 0, tools=True)  # conftest caps: no model has tools
    check("plain_first", fake.raw_requests[-1])
