"""Cleaning and grouping of log text."""

import json
import subprocess
import time

import pytest

from sisyphos_gateway.doctor import journal
from sisyphos_gateway.doctor.clean import MASK, clean, printable
from sisyphos_gateway.doctor.system import Unreadable, run


@pytest.mark.parametrize("text, secret", [
    ("ika : PWD=/ ; USER=root ; COMMAND=/usr/bin/mysql -phunter2 db", "hunter2"),
    ("(root) CMD (backup --pass hunter2)", "hunter2"), ("login password=hunter2 ok", "hunter2"), ('{"password": "hunter2"}', "hunter2"), ("PASSWORD=123456", "123456"),
    ("X-Api-Key: ab12cd", "ab12cd"), ("hf_token=abc123xyz", "abc123xyz"),
    ("Authorization: Bearer abcDEF1234567890", "abcDEF1234567890"),
    ("clone https://me:hunter2@host/x", "hunter2"), ("id " + "a1" * 32, "a1a1a1")])
def test_secrets_are_masked(text, secret):
    assert secret not in clean(text) and MASK in clean(text)


@pytest.mark.parametrize("text", [
    "max_tokens=4096", "Started getty@tty1.service - Getty on tty1.", "Invalid user admin from 198.51.100.7 port 22",
    "ath12k_pci 0000:08:00.0: failed to enable PMF QOS: (-108", "/mnt/disk/models/Some-Long-Model-Name/model.gguf"])
def test_useful_text_stays(text):
    assert clean(text) == text


def test_hidden_characters_go_and_the_result_is_one_short_line():
    assert clean("a\x1b[31mred\x1b[0m\nb\u202ec\u200bd\x07") == "ared bcd"
    assert len(clean("x " * 500)) == 240 and clean("x " * 500).endswith("…")


def test_an_answer_for_the_terminal_keeps_its_lines_and_loses_escape_sequences():
    assert printable("Bir\n\x1b]0;x\x07\x1b[2Jiki\n") == "Bir\n]0;xiki"
    assert printable("yarım \ud83d harf").encode()  # a lone surrogate cannot be printed


def test_cleaning_is_linear_on_hostile_lines():
    started = time.perf_counter()
    for text in ("password" * 5000, "token" * 8000, "://" + "a:" * 20000, "bearer " * 6000, "a-" * 20000, "\x1b[" * 20000):
        clean(text)
    assert time.perf_counter() - started < 1.0


def fake_journal(monkeypatch, items, seen=None):
    def fake(*argv, **_):
        if seen is not None:
            seen.append(argv)
        return "\n".join(json.dumps({"__REALTIME_TIMESTAMP": str(int(at * 1e6)), **rest}) for at, rest in items)
    monkeypatch.setattr(journal, "run", fake)


def test_lines_that_differ_in_numbers_are_one_group(monkeypatch):
    fake_journal(monkeypatch, [(1000 + i, {"MESSAGE": f"ring {i} stuck at 0x{i:08x}", "SYSLOG_IDENTIFIER": "kernel"})
                               for i in range(50)] + [(2000, {"MESSAGE": "other", "SYSLOG_IDENTIFIER": "sshd"})])
    found = journal.search(hours=1, level="error")
    assert found["lines"] == 51 and found["kinds"] == 2 and "truncated" not in found
    assert [g["count"] for g in found["groups"]] == [50, 1]


def test_contains_looks_at_the_text_and_the_source(monkeypatch):
    fake_journal(monkeypatch, [(1, {"MESSAGE": "Failed", "SYSLOG_IDENTIFIER": "sshd"}),
                               (2, {"MESSAGE": "about SSHD", "SYSLOG_IDENTIFIER": "x"}),
                               (3, {"MESSAGE": "none", "SYSLOG_IDENTIFIER": "y"})])
    assert journal.search(hours=1, level="all", contains="sshd")["lines"] == 2


def test_a_cut_off_search_says_from_when_it_covers(monkeypatch):
    monkeypatch.setattr(journal, "MAX_LINES", 2)
    monkeypatch.setattr(journal.entries, "__kwdefaults__", {"level": "all", "limit": 2})
    fake_journal(monkeypatch, [(5, {"MESSAGE": "a"}), (6, {"MESSAGE": "b"})])
    found = journal.search(hours=24, level="all")
    assert found["truncated"] is True and found["covers_from"] == journal.moment(5)


def test_a_line_separator_in_a_message_hides_neither_the_line_nor_the_cut(monkeypatch):
    monkeypatch.setattr(journal.entries, "__kwdefaults__", {"level": "all", "limit": 3})
    lines = [json.dumps({"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": f"disk{end}failed", "SYSLOG_IDENTIFIER": "k"},
                        ensure_ascii=False) for end in ("\u2028", "\x85", " ")]
    monkeypatch.setattr(journal, "run", lambda *a, **k: "\n".join(lines) + "\n")
    found = journal.search(hours=1, level="error")
    assert found["lines"] == 3 and found["truncated"] is True


def test_entries_that_cannot_be_read_still_count_towards_the_cut(monkeypatch):
    monkeypatch.setattr(journal.entries, "__kwdefaults__", {"level": "all", "limit": 2})
    monkeypatch.setattr(journal, "run", lambda *a, **k: 'broken\n{"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": "x"}\n')
    assert journal.search(hours=1, level="all")["truncated"] is True


def test_broken_and_binary_entries_do_not_stop_a_search(monkeypatch):
    monkeypatch.setattr(journal, "run", lambda *a, **k: 'not json\n{"MESSAGE": "no time"}\n'
                        '{"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": [1, 2]}\n')
    assert journal.search(hours=1, level="all")["groups"][0]["example"] == "(metin değil ya da çok uzun)"


def test_a_journal_that_cannot_be_read_is_not_an_empty_journal(monkeypatch):
    monkeypatch.setattr(subprocess, "run", lambda argv, **kw: subprocess.CompletedProcess(argv, 1, b"", b"no permission"))
    with pytest.raises(Unreadable):
        journal.kernel_errors()


def test_every_query_is_bounded_and_uses_an_index(monkeypatch):
    seen = []
    fake_journal(monkeypatch, [(1, {"MESSAGE": "Scheduled restart job", "UNIT": "x.service"})], seen)
    assert journal.restarts() == {"x.service": 1}
    fake_journal(monkeypatch, [(1, {"MESSAGE": "x", "UNIT": "a\u202e\nb.service"})])
    assert journal.restarts() == {"a b.service": 1}
    fake_journal(monkeypatch, [], seen)
    journal.kernel_errors(24, "_KERNEL_DEVICE=+pci:0000:08:00.0")
    for argv in seen:
        assert any(a.startswith("--lines=") for a in argv) and any(a.startswith("--since=-") for a in argv)
        assert not any(a.startswith(("-g", "--grep")) for a in argv)
    assert f"MESSAGE_ID={journal.RESTART_ID}" in seen[0] and "--since=-1h" in seen[0] and "--priority=3" in seen[1]
    assert "_PID=1" in seen[0]  # any local process can write an entry with that message id; only systemd is believed


def test_grouping_twenty_thousand_lines_is_fast():
    lines = [{"at": i, "message": f"GET /api/{i % 40} took {i} ms from 10.0.0.{i % 250}", "source": "uvicorn", "unit": ""}
             for i in range(20_000)]
    started = time.perf_counter()
    journal.groups(lines)
    assert time.perf_counter() - started < 1.0


def test_run_reports_missing_failing_and_slow_commands_without_a_shell(monkeypatch):
    for argv, text in ((("no-such-command",), "çalıştırılamadı"), (("false",), "hata verdi"), (("sleep", "5"), "bitmedi")):
        with pytest.raises(Unreadable, match=text):
            run(*argv, timeout=0.2)
    assert run("echo", "$HOME; id").strip() == "$HOME; id"
    given = {}
    monkeypatch.setattr(subprocess, "run", lambda argv, **kw: given.update(kw) or subprocess.CompletedProcess(argv, 0, b"", b""))
    run("true")
    assert not given.get("shell") and given["stdin"] is subprocess.DEVNULL and "LD_PRELOAD" not in given["env"]
