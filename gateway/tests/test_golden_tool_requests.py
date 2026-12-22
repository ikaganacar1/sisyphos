"""A `tools` + `web` run still sends the same rewrite request as a plain web run (plan P4a T15)."""

import dataclasses

import pytest

# fixed_today is an autouse fixture: importing it activates it here.
from tests.test_golden_requests import GOLDEN, check, fixed_today, golden_search, post  # noqa: F401
from tests.helpers import new_conversation
from tests.tool_helpers import STATUS, TOOL_CAPS, phone


@pytest.fixture
def settings(settings):
    settings.capabilities_file.write_text(TOOL_CAPS)
    return dataclasses.replace(settings, tool_auto_seconds=0.6, tool_ask_seconds=1.2)


def test_the_rewrite_of_a_tools_web_run_is_byte_identical(client, ctx, device, fake):
    ctx.runs._search = golden_search(ctx)
    fake.turns = []
    conversation = new_conversation(client, device["headers"])
    with phone(client, ctx, device, tools=(STATUS,)):
        post(client, device["headers"], conversation["id"], 0, web=True, tools=True)
    rewrite, final = fake.raw_requests[-2:]
    check("web_rewrite", rewrite)
    assert final != (GOLDEN / "web_final.json").read_bytes()
    assert b'"tools"' in final and b'"tools"' not in rewrite
