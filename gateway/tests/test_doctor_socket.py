"""One question over the socket, the client, and root's container list."""

import io
import json
import os
import socketserver
import threading
from pathlib import Path
from types import SimpleNamespace

import pytest

from sisyphos_gateway.doctor import client, probe, serve

REPORT = {"version": 1, "at": "2026-12-22 15:00:00", "findings": [], "unknown": [], "numbers": {}}


@pytest.fixture
def doctor(tmp_path):
    """serve.handle behind a real unix socket, one connection per question as systemd does it."""
    class Handler(socketserver.StreamRequestHandler):
        def handle(self):
            self.wfile.write(json.dumps(serve.handle(self.rfile.readline(serve.MAX_REQUEST + 1))).encode() + b"\n")
    path = str(tmp_path / "doctor.sock")
    with socketserver.ThreadingUnixStreamServer(path, Handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        yield path
        server.shutdown()


def test_questions_over_the_socket(doctor, monkeypatch):
    monkeypatch.setattr(serve.report, "build", lambda: REPORT)
    assert client.report(doctor) == REPORT
    assert client.tool("server.check", {"topic": "x"}, doctor)["error"].startswith("topic must be")


@pytest.mark.parametrize("line, message", [(b"x\n", "invalid JSON"), (b"[]\n", "invalid request"), (b"{}\n", "unknown operation"),
                                           (b'{"op": "exec"}\n', "unknown operation"), (b"[" * 9000, "too large"),
                                           (b"[" * 8000, "invalid JSON")])
def test_bad_requests_get_an_answer(line, message):
    assert message in serve.handle(line)["error"]


def test_a_missing_a_closed_and_a_half_answering_service(tmp_path):
    with pytest.raises(client.DoctorUnavailable, match="çalışmıyor"):
        client.report(str(tmp_path / "none.sock"))
    path = str(tmp_path / "half.sock")

    class Half(socketserver.StreamRequestHandler):
        def handle(self):
            self.rfile.readline()
            self.wfile.write(b'{"findings": [')
    with socketserver.UnixStreamServer(path, Half) as server:
        threading.Thread(target=server.handle_request, daemon=True).start()
        with pytest.raises(client.DoctorUnavailable, match="yarım"):
            client.report(path)
        if os.geteuid() != 0:  # root ignores the mode
            Path(path).chmod(0)
            with pytest.raises(client.DoctorUnavailable, match="iznin yok"):
                client.report(path)


def test_the_container_list_is_replaced_whole_and_readable(tmp_path):
    target = tmp_path / "docker.json"
    line = '{"name":"web","state":"running","status":"Up 2 days (healthy)"}'
    probe.write(probe.snapshot(line + "\n\n", 12.9), target)
    assert json.loads(target.read_text()) == {"at": 12, "containers": [json.loads(line)]}
    assert target.stat().st_mode & 0o777 == 0o644 and list(tmp_path.iterdir()) == [target]


def test_the_probe_takes_no_input():
    assert probe.COMMAND[:2] == ("/usr/bin/docker", "ps") and "sys.argv" not in Path(probe.__file__).read_text()


def test_a_complete_answer_counts_even_when_the_connection_stays_open(tmp_path):
    """A reader stuck on a dead disk cannot be killed and keeps the connection open after the answer was written."""
    path, end = str(tmp_path / "stuck.sock"), threading.Event()

    class Stuck(socketserver.StreamRequestHandler):
        def handle(self):
            self.rfile.readline()
            self.wfile.write(json.dumps(REPORT).encode() + b"\n")
            end.wait(20)
    with socketserver.UnixStreamServer(path, Stuck) as server:
        threading.Thread(target=server.handle_request, daemon=True).start()
        try:
            assert client.request({"op": "report"}, path, timeout=3) == REPORT
        finally:
            end.set()


def test_text_that_is_not_valid_unicode_crosses_the_socket(doctor):
    found = client.tool("server.check", {"topic": "\ud83d"}, doctor)
    assert found["error"].startswith("topic must be")


def test_the_service_answers_in_plain_ascii(monkeypatch, capsysbinary):
    monkeypatch.setattr(serve, "handle", lambda line: {"x": "ş\ud83d"})
    monkeypatch.setattr(serve.sys, "stdin", SimpleNamespace(buffer=io.BytesIO(b"{}\n")))
    serve.main()
    assert json.loads(capsysbinary.readouterr().out) == {"x": "ş\ud83d"}
