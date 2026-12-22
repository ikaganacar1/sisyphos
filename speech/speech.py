"""Speech for the gateway: written down and read aloud, by local models on the CPU (voice design §3.1).

HTTP on the unix socket that systemd passes in. Nothing that was said or read is logged or written to disk.

    POST /transcribe   16 kHz mono 16-bit PCM            -> {"text": "..."}, empty when nobody spoke
    POST /speak        {"text": "...", "voice": "ahenk"} -> audio/ogg (Opus)
"""

import io
import json
import logging
import os
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from socketserver import ThreadingMixIn, UnixStreamServer

LOG = logging.getLogger("speech")
FILES = Path(os.getenv("SISYPHOS_SPEECH_FILES", "files"))  # what files.lock lists
RATE = 16_000
MAX_AUDIO = 120 * RATE * 2  # two minutes
MAX_TEXT = 1000
IDLE_SECONDS = 15 * 60  # then the process ends and gives its memory back; systemd keeps the socket
THREADS = 4
# Names the recogniser would otherwise write as Turkish words that sound alike.
HOTWORDS = ("Sisyphos Qwen Muse Docker Kotlin Python Android Tailscale systemd nginx vLLM llama-swap Wi-Fi GPU SQL TLS "
            "JSON YAML commit token").split()


class Refused(Exception):
    """The request cannot be answered; the message is for the gateway's log."""


def recogniser():
    import balbal
    import numpy as np
    model = balbal.load("balbal-v2", model_dir=str(FILES / "balbal-v2"), threads=THREADS)

    def transcribe(pcm: bytes) -> str:
        samples = np.frombuffer(pcm, "<i2").astype("float32") / 32768
        result = model.transcribe(samples, RATE, hotwords=HOTWORDS)
        return "" if result["no_speech"] else result["text"].strip()
    return transcribe


def ahenk():
    import torch
    sys.path[:0] = [str(FILES / "lib"), str(FILES / "ahenk")]  # trnorm and the model's own loader, pinned in files.lock
    from ahenk_cep import AhenkCep
    torch.set_num_threads(THREADS)
    model = AhenkCep(FILES / "ahenk/student.pt", FILES / "ahenk/decoder.pt")
    model.engine._batch_size = 1  # else its first sentence takes 16 s: it measures the best size and cannot keep it
    return lambda text: ogg(*model.say(text))


def antalia():
    from antalia_mini import Antalia
    model = Antalia(FILES / "antalia", device="cpu", threads=THREADS)

    def speak(text: str) -> bytes:
        speech = model.say(text, seed=0)
        return ogg(speech.audio, speech.sample_rate)
    return speak


VOICES = {"ahenk": ahenk, "antalia": antalia}


def ogg(samples, rate: int) -> bytes:
    import soundfile
    out = io.BytesIO()
    soundfile.write(out, samples.squeeze(), rate, format="OGG", subtype="OPUS")
    return out.getvalue()


class Engine:
    """A model that loads at its first use and answers one question at a time."""

    def __init__(self, load):
        self._load, self._run, self._lock = load, None, threading.Lock()

    def __call__(self, value):
        with self._lock:
            if self._run is None:
                started = time.monotonic()
                self._run = self._load()
                LOG.info("%s loaded in %.1f s", self._load.__name__, time.monotonic() - started)
            return self._run(value)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 30  # a client that stops sending does not hold a thread

    def do_POST(self):
        self.close_connection = True
        try:
            kind, body = self._answer()
        except Refused as exc:
            return self._send(400, "application/json", json.dumps({"error": str(exc)}).encode())
        except Exception:
            LOG.exception("%s failed", self.path)
            return self._send(500, "application/json", b'{"error": "failed"}')
        self._send(200, kind, body)

    def _answer(self) -> tuple[str, bytes]:
        engines = self.server.engines
        if self.path == "/transcribe":
            pcm = self._body(MAX_AUDIO)
            if not pcm or len(pcm) % 2:
                raise Refused("not 16-bit PCM")
            return "application/json", json.dumps({"text": engines["transcribe"](pcm)}).encode()
        if self.path == "/speak":
            try:
                request = json.loads(self._body(MAX_TEXT * 8))
                text, voice = request["text"], engines[request["voice"]]
            except (ValueError, KeyError, TypeError) as exc:
                raise Refused("bad request") from exc
            if not isinstance(text, str) or not text.strip() or len(text) > MAX_TEXT or request["voice"] not in VOICES:
                raise Refused("bad request")
            return "audio/ogg", voice(text)
        raise Refused("unknown path")

    def _body(self, limit: int) -> bytes:
        length = self.headers.get("Content-Length", "")
        if not length.isdigit() or int(length) > limit:
            raise Refused("no length, or too long")
        body = self.rfile.read(int(length))
        if len(body) != int(length):
            raise Refused("the body ended early")
        return body

    def _send(self, status: int, kind: str, body: bytes) -> None:
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_args):  # the default writes a line for every request, and expects a network address
        pass


class Server(ThreadingMixIn, UnixStreamServer):
    daemon_threads = True

    def __init__(self, listening: socket.socket, engines: dict | None = None):
        super().__init__(listening.getsockname(), Handler, bind_and_activate=False)
        self.socket.close()
        self.socket = listening
        self.engines = engines or {"transcribe": Engine(recogniser), **{name: Engine(load) for name, load in VOICES.items()}}
        self.busy, self._last, self._count = 0, time.monotonic(), threading.Lock()

    def process_request(self, request, client_address):
        with self._count:  # here, not in the request's thread: the idle check may run before that thread does
            self.busy += 1
        super().process_request(request, client_address)

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            with self._count:
                self.busy -= 1
                self._last = time.monotonic()

    def serve_until_idle(self, seconds: float = IDLE_SECONDS) -> None:
        """A request that arrives while the process ends waits in systemd's socket and starts the next one."""
        self.timeout = min(seconds, 30)
        while self.busy or time.monotonic() - self._last < seconds:
            self.handle_request()


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    if os.getenv("LISTEN_FDS") != "1":
        sys.exit("speech: started by sisyphos-speech.socket only")
    Server(socket.socket(fileno=3)).serve_until_idle()


if __name__ == "__main__":
    main()
