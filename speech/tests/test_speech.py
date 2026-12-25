"""The service around the models: protocol, limits, one question at a time, and the end after an idle time."""

import http.client
import json
import socket
import sys
import threading
import time
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import speech  # noqa: E402


class UnixConnection(http.client.HTTPConnection):
    def __init__(self, path):
        super().__init__("localhost", timeout=5)
        self._path = str(path)

    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX)
        self.sock.settimeout(5)
        self.sock.connect(self._path)


@pytest.fixture
def service(tmp_path):
    listening = socket.socket(socket.AF_UNIX)
    listening.bind(str(tmp_path / "s.sock"))
    listening.listen()
    heard = []

    def engine(name, answer):
        def load():
            heard.append(("load", name))
            return lambda value: heard.append((name, value)) or answer(value)
        return speech.Engine(load)

    def broken(_value):
        raise RuntimeError("secret words")
    server = speech.Server(listening, {"transcribe": engine("transcribe", lambda pcm: f"{len(pcm)} bayt"),
                                       "ahenk": engine("ahenk", lambda text: b"OggS" + text.encode()),
                                       "antalia": engine("antalia", broken)})
    thread = threading.Thread(target=server.serve_until_idle, args=(0.3,), daemon=True)
    thread.start()

    def post(path, body, headers=None):
        connection = UnixConnection(tmp_path / "s.sock")
        try:
            connection.request("POST", path, body, headers or {})
        except ConnectionError:
            pass  # refused by its headers alone, before the body was sent: the answer is there all the same
        answer = connection.getresponse()
        return answer.status, answer.headers["Content-Type"], answer.read()
    post.heard, post.thread, post.path = heard, thread, tmp_path / "s.sock"
    yield post
    thread.join(5)
    listening.close()


def test_transcribes_pcm(service):
    status, kind, body = service("/transcribe", b"\0\0" * 8)
    assert (status, kind, json.loads(body)) == (200, "application/json", {"text": "16 bayt"})


def test_speaks_with_the_named_voice(service):
    status, kind, body = service("/speak", json.dumps({"text": "Merhaba.", "voice": "ahenk"}))
    assert (status, kind, body) == (200, "audio/ogg", b"OggSMerhaba.")


def test_a_model_loads_once_and_only_when_it_is_needed(service):
    service("/transcribe", b"\0\0")
    service("/transcribe", b"\0\0")
    assert [event for event in service.heard if event[0] == "load"] == [("load", "transcribe")]


@pytest.mark.parametrize("path,body", [
    ("/transcribe", b""), ("/transcribe", b"\0\0\0"), ("/other", b"\0\0"),
    ("/speak", b"not json"), ("/speak", b"[]"), ("/speak", b'{"text": "a"}'),
    ("/speak", b'{"text": " ", "voice": "ahenk"}'), ("/speak", b'{"text": 5, "voice": "ahenk"}'),
    ("/speak", b'{"text": "a", "voice": "unknown"}'), ("/speak", b'{"text": "a", "voice": []}'),
    ("/speak", b'{"text": "a", "voice": "transcribe"}'),
    ("/speak", json.dumps({"text": "a" * (speech.MAX_TEXT + 1), "voice": "ahenk"})),
])
def test_refuses_what_it_does_not_understand(service, path, body):
    assert service(path, body)[0] == 400
    assert [event for event in service.heard if event[0] != "load"] == []


def test_refuses_too_much_audio_before_reading_it(service):
    connection = UnixConnection(service.path)
    connection.putrequest("POST", "/transcribe")
    connection.putheader("Content-Length", str(speech.MAX_AUDIO + 2))
    connection.endheaders()  # and not one byte of the body
    assert connection.getresponse().status == 400


def test_a_failing_model_answers_500_and_the_service_goes_on(service):
    status, _, body = service("/speak", json.dumps({"text": "x", "voice": "antalia"}))
    assert (status, body) == (500, b'{"error": "failed"}')
    assert service("/transcribe", b"\0\0")[0] == 200


def test_ends_after_an_idle_time_but_not_during_a_request(tmp_path):
    listening = socket.socket(socket.AF_UNIX)
    listening.bind(str(tmp_path / "s.sock"))
    listening.listen()

    def slow():
        return lambda _pcm: time.sleep(0.8) or "bitti"
    server = speech.Server(listening, {"transcribe": speech.Engine(slow)})
    thread = threading.Thread(target=server.serve_until_idle, args=(0.3,), daemon=True)
    thread.start()
    connection = UnixConnection(tmp_path / "s.sock")
    connection.request("POST", "/transcribe", b"\0\0")
    assert json.loads(connection.getresponse().read()) == {"text": "bitti"}
    thread.join(3)
    assert not thread.is_alive()
    listening.close()


def test_a_request_accepted_in_the_last_moment_counts_at_once(tmp_path):
    """Counted in its own thread it could still be missed by the check that ends the process."""
    listening = socket.socket(socket.AF_UNIX)
    listening.bind(str(tmp_path / "s.sock"))
    listening.listen()
    server = speech.Server(listening, {"transcribe": speech.Engine(lambda: lambda _pcm: "")})
    started = []
    server.process_request_thread = lambda *_args: started.append(server.busy)
    client = socket.socket(socket.AF_UNIX)
    client.connect(str(tmp_path / "s.sock"))
    server.handle_request()
    assert server.busy == 1
    client.close()
    listening.close()


def test_files_lock_pins_every_file():
    lines = (Path(speech.__file__).parent / "files.lock").read_text().splitlines()
    rows = [line.split() for line in lines if not line.startswith("#")]
    assert rows and all(len(row) == 3 for row in rows)
    for digest, place, address in rows:
        assert len(digest) == 64 and int(digest, 16)
        assert not place.startswith("/") and ".." not in place
        assert address.startswith("https://") and "/main/" not in address
