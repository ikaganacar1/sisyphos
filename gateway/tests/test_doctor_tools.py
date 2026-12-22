"""The three tools: what they refuse, and what they bring."""

import json

import pytest

from sisyphos_gateway.doctor import facts, journal, tools
from sisyphos_gateway.doctor.system import Unreadable


@pytest.mark.parametrize("name, arguments, message", [
    ("server.run", {}, "unknown tool"), (None, {}, "unknown tool"), ([], {}, "unknown tool"),
    ("server.check", None, "unknown argument"),
    ("server.check", {}, "missing argument"), ("server.check", {"topic": "disk; id"}, "topic must be"),
    ("server.check", {"topic": ["disk"]}, "topic must be"), ("server.check", {"topic": "disk", "cmd": "id"}, "unknown argument"),
    ("server.service", {"unit": "--help"}, "plain systemd unit"), ("server.service", {"unit": "a b"}, "plain systemd unit"),
    ("server.service", {"unit": "../x"}, "plain systemd unit"), ("server.service", {"unit": "x\n"}, "plain systemd unit"),
    ("server.logs", {"level": "debug", "hours": 1}, "level must be"),
    ("server.logs", {"level": ["all"], "hours": 1}, "level must be"), ("server.logs", {"level": "error", "hours": 0}, "hours"),
    ("server.logs", {"level": "error", "hours": 721}, "hours"), ("server.logs", {"level": "error", "hours": True}, "hours"),
    ("server.logs", {"level": "error", "hours": "1"}, "hours"), ("server.logs", {"level": "all", "hours": 7}, "at most 6 hours"),
    ("server.logs", {"level": "error", "hours": 1, "contains": "x" * 81}, "contains"),
    ("server.logs", {"level": "error", "hours": 1, "unit": "-u"}, "plain systemd unit")])
def test_a_call_that_is_not_allowed_runs_nothing(monkeypatch, name, arguments, message):
    def never(*a, **k):
        raise AssertionError("ran")
    monkeypatch.setattr(tools, "run", never)
    monkeypatch.setattr(journal, "run", never)
    assert message in tools.call(name, arguments)["error"]


def test_a_unit_name_gets_its_suffix_and_stays_behind_the_options(monkeypatch):
    seen = []
    monkeypatch.setattr(tools, "run", lambda *argv, **k: seen.append(argv) or "LoadState=loaded\nActiveState=active\n")
    monkeypatch.setattr(journal, "run", lambda *argv, **k: seen.append(argv) or "")
    assert tools.call("server.service", {"unit": "llama-swap"})["state"]["ActiveState"] == "active"
    assert seen[0][-2:] == ("--", "llama-swap.service") and "--unit=llama-swap.service" in seen[1]


def test_a_unit_of_the_desktop_session_is_not_called_missing(monkeypatch):
    monkeypatch.setattr(tools, "run", lambda *argv, **k: "LoadState=not-found\n")
    assert "desktop session" in tools.call("server.service", {"unit": "xdg-desktop-portal"})["error"]


def test_the_network_check_brings_the_drivers_own_errors(monkeypatch):
    seen = []
    card = {"name": "wlp1s0", "wifi": True, "up": False, "carrier": False, "manager_state": "connected",
            "driver": "ath12k_pci", "bus": "pci", "address": "0000:08:00.0"}
    monkeypatch.setattr(facts, "links", lambda: [card])
    monkeypatch.setitem(tools.CHECKS["network"], "cards", lambda: [card])
    monkeypatch.setitem(tools.CHECKS["network"], "routing", lambda: {"default_via": ["enp1s0"]})
    monkeypatch.setitem(tools.CHECKS["network"], "names", lambda: {"resolve": True})
    monkeypatch.setattr(journal, "run", lambda *argv, **k: seen.append(argv) or json.dumps(
        {"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": "ring 5 stuck", "SYSLOG_IDENTIFIER": "kernel"}))
    found = tools.call("server.check", {"topic": "network"})
    assert found["driver_errors"][0]["driver"] == "ath12k_pci" and found["driver_errors"][0]["lines"] == 1
    driver_query = next(argv for argv in seen if "_KERNEL_DEVICE=+pci:0000:08:00.0" in argv)
    assert "--boot=0" in driver_query  # what an earlier boot had is over


def test_a_model_that_failed_to_start_stands_apart_from_the_rest_of_the_log(monkeypatch):
    lines = ["model muse starting"] * 40 + ["starting muse failed: upstream command exited prematurely"]
    monkeypatch.setattr(facts, "_panel", lambda path: {"muse": {"value": "ready"}, "old": "unloaded"})
    monkeypatch.setattr(journal, "run", lambda *argv, **k: "\n".join(json.dumps(
        {"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": line, "SYSLOG_IDENTIFIER": "llama-swap"}) for line in lines))
    monkeypatch.setitem(tools.CHECKS["models"], "models", facts.models)
    found = tools.call("server.check", {"topic": "models"})
    assert found["models"]["active"] == {"muse": "ready"} and found["failures"]["lines"] == 1
    assert "exited prematurely" in found["failures"]["groups"][0]["example"]


@pytest.mark.parametrize("topic, key, line, level, found", [
    ("gpu", "errors", "NVRM: Xid (PCI:0000:0d:00): 13, Graphics Exception", "4", 1),
    ("memory", "killed", "Memory cgroup out of memory: Killed process 9 (x)", "3", 1),
    ("disk", "errors", "ata3.00: failed command: READ", "4", 1), ("disk", "errors", "some fatal data error", "4", 0),
    ("disk", "errors", "nvme nvme0: I/O tag 5 (0005) opcode 0x2 (I/O Cmd) QID 3 timeout, reset controller", "4", 1),
    ("disk", "errors", "block nvme0n1: No UUID available providing old NGUID", "4", 0)])
def test_a_topic_brings_its_own_kernel_lines(monkeypatch, topic, key, line, level, found):
    seen = []
    monkeypatch.setattr(journal, "run", lambda *argv, **k: seen.append(argv) or json.dumps(
        {"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": line, "SYSLOG_IDENTIFIER": "kernel"}))
    assert tools.CHECKS[topic][key]()["lines"] == found and f"--priority={level}" in seen[0]


def test_the_network_topic_says_when_network_manager_cannot_be_asked(monkeypatch):
    def fake(*argv, **_):
        if argv[0] == "nmcli":
            raise Unreadable("nmcli hata verdi (kod 8)")
        return "[]"
    monkeypatch.setattr(facts, "run", fake)
    monkeypatch.setattr(journal, "run", lambda *a, **k: "")
    assert {"check": "network_manager", "reason": "nmcli hata verdi (kod 8)"} in tools.call(
        "server.check", {"topic": "network"})["unknown"]


def test_every_topic_of_the_schema_has_a_check():
    assert set(tools.CHECKS) == set(tools.TOPICS) == set(tools.SCHEMAS["server.check"][1]["properties"]["topic"]["enum"])


def test_a_long_result_is_shortened_and_says_so(monkeypatch):
    monkeypatch.setitem(tools.CHECKS, "containers", {"containers": lambda: [{"name": "x" * 60, "n": i} for i in range(900)]})
    found = tools.call("server.check", {"topic": "containers"})
    assert found["shortened"] is True and len(json.dumps(found, ensure_ascii=False).encode()) <= tools.RESULT_LIMIT


def test_the_schemas_are_closed():
    assert all(schema["additionalProperties"] is False for _, schema in tools.SCHEMAS.values())
