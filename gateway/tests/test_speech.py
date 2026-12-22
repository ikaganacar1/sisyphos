"""Speech through the gateway, against the real service (speech/speech.py) with engines that need no model."""

import socket
import sys
import threading
import time
from pathlib import Path

import pytest

from sisyphos_gateway.routes import speech as routes
from tests.helpers import new_conversation, wait_run

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "speech"))
import speech as service  # noqa: E402

FIRST = "Kart kapalı görünüyor ve sürücü yanıt vermiyor."


@pytest.fixture
def heard():
    return []


@pytest.fixture
def speaking(settings, heard):
    listening = socket.socket(socket.AF_UNIX)
    listening.bind(settings.speech_socket)
    listening.listen()

    def engine(name, answer):
        return service.Engine(lambda: lambda value: heard.append((name, value)) or answer(value))
    server = service.Server(listening, {"transcribe": engine("transcribe", lambda pcm: "" if not any(pcm) else "Merhaba."),
                                        "ahenk": engine("ahenk", lambda text: b"OggS ahenk"),
                                        "antalia": engine("antalia", lambda text: b"OggS antalia")})
    server.timeout, stop = 0.05, threading.Event()

    def serve():
        while not stop.is_set():
            server.handle_request()
    thread = threading.Thread(target=serve, daemon=True)
    yield thread.start()
    stop.set()
    thread.join(5)
    listening.close()


@pytest.fixture
def answer(ctx):
    conversation = ctx.store.create_conversation("Deneme")

    def add(text, status="done", role="assistant"):
        return ctx.store.add_message(conversation["id"], role, text, status=status)
    add.conversation = conversation["id"]
    return add


def test_what_was_said_comes_back_as_text(client, device, speaking, heard):
    response = client.post("/api/v1/speech/transcriptions", headers=device["headers"], content=b"\1\0" * 100)
    assert (response.status_code, response.json()) == (200, {"text": "Merhaba."})
    assert heard == [("transcribe", b"\1\0" * 100)]
    assert client.post("/api/v1/speech/transcriptions", headers=device["headers"], content=bytes(100)).json() == {"text": ""}


@pytest.mark.parametrize("size,status,code", [(0, 422, "invalid_audio"), (3, 422, "invalid_audio"),
                                              (routes.MAX_AUDIO + 2, 413, "too_large")])
def test_sound_that_is_none_or_too_long(client, device, speaking, heard, size, status, code):
    response = client.post("/api/v1/speech/transcriptions", headers=device["headers"], content=bytes(size))
    assert (response.status_code, response.json()["error"]["code"], heard) == (status, code, [])


def test_the_two_limits_are_the_same():
    assert routes.MAX_AUDIO == service.MAX_AUDIO


def test_both_need_a_paired_phone(client, speaking, answer, heard):
    assert client.post("/api/v1/speech/transcriptions", content=b"\1\0").status_code == 401
    assert client.get(f"/api/v1/messages/{answer(FIRST)['id']}/speech/0").status_code == 401
    assert heard == []


def test_an_answer_is_read_piece_by_piece_until_there_are_no_more(client, device, speaking, answer, heard):
    message = answer(f"**{FIRST}** Yeniden başlatmak düzeltir.")
    base = f"/api/v1/messages/{message['id']}/speech"
    first = client.get(f"{base}/0", headers=device["headers"])
    assert (first.status_code, first.headers["content-type"], first.content) == (200, "audio/ogg", b"OggS ahenk")
    assert client.get(f"{base}/1?voice=antalia", headers=device["headers"]).content == b"OggS antalia"
    assert client.get(f"{base}/2", headers=device["headers"]).status_code == 204
    assert heard == [("ahenk", FIRST), ("antalia", "Yeniden başlatmak düzeltir.")]


def test_reading_begins_while_the_answer_is_written(client, device, speaking, answer, ctx, heard, monkeypatch):
    monkeypatch.setattr(routes, "LOOK_SECONDS", 0.02)
    message = answer("Kart kapalı", status="pending")

    def write():
        time.sleep(0.2)
        ctx.store.update_message(message["id"], text=FIRST + " S")
    writer = threading.Thread(target=write)
    writer.start()
    assert client.get(f"/api/v1/messages/{message['id']}/speech/0", headers=device["headers"]).status_code == 200
    writer.join()
    assert heard == [("ahenk", FIRST)]


def test_a_sentence_that_does_not_come_ends_the_wait_not_the_reading(client, device, speaking, answer, monkeypatch):
    monkeypatch.setattr(routes, "WAIT_SECONDS", 0.1)
    message = answer("", status="pending")
    assert client.get(f"/api/v1/messages/{message['id']}/speech/0", headers=device["headers"]).status_code == 202


def test_only_answers_of_conversations_that_are_there_are_read(client, device, speaking, answer, ctx, heard):
    question, message = answer(FIRST, role="user"), answer(FIRST)
    ctx.store.delete_conversation(answer.conversation)
    for identity in ("yok", question["id"], message["id"]):
        assert client.get(f"/api/v1/messages/{identity}/speech/0", headers=device["headers"]).status_code == 404
    assert heard == []


@pytest.mark.parametrize("path", ["-1", "x", "0?voice=yok", "99999999"])
def test_bad_pieces_and_voices(client, device, speaking, answer, path):
    response = client.get(f"/api/v1/messages/{answer(FIRST)['id']}/speech/{path}", headers=device["headers"])
    assert response.status_code == 422


def test_without_the_service_the_phone_is_told(client, device, answer):
    assert client.get("/api/v1/hello", headers=device["headers"]).json()["speech"] is False
    for response in (client.post("/api/v1/speech/transcriptions", headers=device["headers"], content=b"\1\0"),
                     client.get(f"/api/v1/messages/{answer(FIRST)['id']}/speech/0", headers=device["headers"])):
        assert (response.status_code, response.json()["error"]["code"]) == (503, "speech_unavailable")


def test_with_the_service_the_phone_offers_it(client, device, speaking):
    assert client.get("/api/v1/hello", headers=device["headers"]).json()["speech"] is True


def test_a_run_from_start_to_end_can_be_read(client, device, speaking, heard):
    """The states are the run manager's own, not the test's: a reader that asks at once gets the whole answer."""
    headers = device["headers"]
    conversation = new_conversation(client, headers)
    run = client.post(f"/api/v1/conversations/{conversation['id']}/messages", headers=headers,
                      json={"client_msg_id": "speech-0001", "text": "selam"}).json()
    number = 0
    while (response := client.get(f"/api/v1/messages/{run['assistant_message_id']}/speech/{number}", headers=headers)).status_code != 204:
        assert response.status_code == 200, response.text
        number += 1
    wait_run(client, headers, run["run_id"])
    messages = client.get(f"/api/v1/conversations/{conversation['id']}", headers=headers).json()["messages"]
    assert " ".join(text for _, text in heard) == messages[-1]["text"] == "Merhaba!"
