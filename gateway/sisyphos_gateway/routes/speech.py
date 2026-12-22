import asyncio
import logging
import time
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Path, Request, Response

from .. import speech
from ..deps import app_state, current_device
from ..errors import ApiError
from ..speechtext import pieces
from .conversations import existing

LOG = logging.getLogger(__name__)
router = APIRouter()
MAX_AUDIO = 120 * 16_000 * 2  # two minutes of 16 kHz mono 16-bit PCM
WAIT_SECONDS = 20.0  # how long one request waits for a sentence that is not written yet
LOOK_SECONDS = 0.25


def unavailable(exc: speech.SpeechUnavailable) -> ApiError:
    LOG.warning("speech unavailable: %s", exc)
    return ApiError(503, "speech_unavailable", "Ses servisi çalışmıyor.")


@router.post("/speech/transcriptions")
async def transcribe(request: Request, state=Depends(app_state), _=Depends(current_device)):
    """What was said, as text for the composer; empty when nobody spoke. The sound is not kept."""
    pcm = bytearray()
    async for chunk in request.stream():
        pcm += chunk
        if len(pcm) > MAX_AUDIO:
            raise ApiError(413, "too_large", "Kayıt 2 dakikadan uzun olamaz.")
    if not pcm or len(pcm) % 2:
        raise ApiError(422, "invalid_audio", "Ses kaydı okunamadı.")
    try:
        return {"text": await speech.transcribe(bytes(pcm), state.settings.speech_socket)}
    except speech.SpeechUnavailable as exc:
        raise unavailable(exc) from exc


@router.get("/messages/{message_id}/speech/{number}")
async def message_speech(message_id: str, number: Annotated[int, Path(ge=0, le=10_000)],
                         voice: Literal["ahenk", "antalia"] = "ahenk",
                         state=Depends(app_state), _=Depends(current_device)):
    """Piece `number` of an answer, read aloud. 202: not written yet, ask again. 204: there are no more pieces."""
    give_up = time.monotonic() + WAIT_SECONDS
    while True:
        message = state.store.get_message(message_id)
        if message is None or message["role"] != "assistant":
            raise ApiError(404, "message_not_found", "Mesaj bulunamadı.")
        existing(state, message["conversation_id"])
        done = message["status"] != "pending"
        ready = pieces(message["text"], done)
        if number < len(ready):
            break
        if done:
            return Response(status_code=204)
        if time.monotonic() >= give_up:
            return Response(status_code=202)
        await asyncio.sleep(LOOK_SECONDS)
    try:
        sound = await speech.speak(ready[number], voice, state.settings.speech_socket)
    except speech.SpeechUnavailable as exc:
        raise unavailable(exc) from exc
    return Response(sound, media_type="audio/ogg", headers={"Cache-Control": "no-store"})
