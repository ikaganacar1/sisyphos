"""Ask sisyphos-speech over its unix socket (voice design §3.1)."""

import httpx

SOCKET = "/run/sisyphos-speech/speech.sock"
TIMEOUT = httpx.Timeout(60, connect=4)  # the first request also starts the service and loads the model


class SpeechUnavailable(Exception):
    pass


async def _post(path: str, socket: str, **body) -> httpx.Response:
    try:
        async with httpx.AsyncClient(transport=httpx.AsyncHTTPTransport(uds=socket), timeout=TIMEOUT) as client:
            answer = await client.post(f"http://speech{path}", **body)
    except httpx.HTTPError as exc:
        raise SpeechUnavailable(type(exc).__name__) from exc
    if answer.status_code != 200:
        raise SpeechUnavailable(f"HTTP {answer.status_code}")
    return answer


async def transcribe(pcm: bytes, socket: str = SOCKET) -> str:
    return (await _post("/transcribe", socket, content=pcm)).json()["text"]


async def speak(text: str, voice: str, socket: str = SOCKET) -> bytes:
    return (await _post("/speak", socket, json={"text": text, "voice": voice})).content
