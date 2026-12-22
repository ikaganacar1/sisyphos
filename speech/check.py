"""Every voice says a sentence and the recogniser writes it down: python -I check.py <socket>. The installer runs it."""

import http.client
import io
import json
import socket
import sys

import soundfile
from scipy.signal import resample_poly

SENTENCE = "Bu bir ses denemesidir, sakın yeniden başlatma."
EXPECTED = "sakın yeniden başlatma"


class Connection(http.client.HTTPConnection):
    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self.host)


def post(path: str, body: bytes) -> bytes:
    connection = Connection(sys.argv[1], timeout=90)
    connection.request("POST", path, body, {"Host": "speech"})
    answer = connection.getresponse()
    if answer.status != 200:
        sys.exit(f"{path}: HTTP {answer.status}")
    return answer.read()


for voice in ("ahenk", "antalia"):
    samples, rate = soundfile.read(io.BytesIO(post("/speak", json.dumps({"text": SENTENCE, "voice": voice}).encode())))
    pcm = (resample_poly(samples, 16_000, rate) * 32767).astype("<i2").tobytes()
    text = json.loads(post("/transcribe", pcm))["text"]
    print(f"{voice}: {text}")
    if EXPECTED not in text:
        sys.exit(f"{voice}: expected {EXPECTED!r}")
