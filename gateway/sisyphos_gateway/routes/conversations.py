from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, Field

from ..deps import app_state, current_device
from ..errors import ApiError

router = APIRouter()
PAGE = 50


class ConversationIn(BaseModel):
    title: str | None = Field(None, min_length=1, max_length=120)
    model: str | None = Field(None, min_length=1, max_length=128)


def conversation_view(conversation: dict) -> dict:
    return {key: conversation[key] for key in ("id", "title", "model", "created_at", "updated_at")}


def message_view(message: dict) -> dict:
    return {key: message[key] for key in ("id", "role", "text", "model", "status", "sources", "attachments",
                                          "created_at")}


def existing(state, conversation_id: str) -> dict:
    conversation = state.store.get_conversation(conversation_id)
    if conversation is None:
        raise ApiError(404, "conversation_not_found", "Sohbet bulunamadı.")
    return conversation


async def require_model(state, name: str | None) -> None:
    if name is not None and not await state.catalog.exists(name):
        raise ApiError(404, "model_not_found", "Model bulunamadı.")


@router.get("/conversations")
async def list_conversations(cursor: str | None = None, state=Depends(app_state), _=Depends(current_device)):
    try:
        items, next_cursor = state.store.list_conversations(cursor)
    except ValueError as exc:
        raise ApiError(400, "invalid_cursor", "Sayfa imleci geçersiz.") from exc
    return {"items": [conversation_view(c) for c in items], "next_cursor": next_cursor}


@router.post("/conversations", status_code=201)
async def create_conversation(body: ConversationIn, state=Depends(app_state), _=Depends(current_device)):
    await require_model(state, body.model)
    return conversation_view(state.store.create_conversation(body.title, body.model))


@router.get("/conversations/{conversation_id}")
async def get_conversation(conversation_id: str, before: str | None = None, state=Depends(app_state),
                     _=Depends(current_device)):
    conversation = existing(state, conversation_id)
    if before is not None:
        anchor = state.store.get_message(before)
        if anchor is None or anchor["conversation_id"] != conversation_id:
            raise ApiError(404, "message_not_found", "Mesaj bulunamadı.")
    messages = state.store.list_messages(conversation_id, before=before, limit=PAGE + 1)
    has_more = len(messages) > PAGE
    return {"conversation": conversation_view(conversation),
            "messages": [message_view(m) for m in messages[-PAGE:]], "has_more": has_more}


@router.patch("/conversations/{conversation_id}")
async def patch_conversation(conversation_id: str, body: ConversationIn, state=Depends(app_state),
                       _=Depends(current_device)):
    existing(state, conversation_id)
    if body.title is None and body.model is None:
        raise ApiError(422, "empty_patch", "Değiştirilecek bir alan yok.")
    await require_model(state, body.model)
    conversation = state.store.update_conversation(conversation_id, title=body.title, model=body.model)
    state.bus.publish("conversation.updated", {"conversation_id": conversation_id})
    return conversation_view(conversation)


@router.delete("/conversations/{conversation_id}", status_code=204)
async def delete_conversation(conversation_id: str, state=Depends(app_state), _=Depends(current_device)):
    if not state.store.delete_conversation(conversation_id):
        raise ApiError(404, "conversation_not_found", "Sohbet bulunamadı.")
    state.runs.cancel_conversation(conversation_id)
    return Response(status_code=204)


class MessageIn(BaseModel):
    client_msg_id: str = Field(min_length=8, max_length=64)
    text: str = Field(min_length=1, max_length=32_000)
    model: str | None = Field(None, min_length=1, max_length=128)
    web: bool = False
    attachments: list[str] = Field(default_factory=list, max_length=8)


@router.post("/conversations/{conversation_id}/messages", status_code=202)
async def post_message(conversation_id: str, body: MessageIn, state=Depends(app_state),
                       device: dict = Depends(current_device)):
    conversation = existing(state, conversation_id)
    if not body.text.strip():
        raise ApiError(422, "empty_message", "Mesaj boş olamaz.")
    message_id, run_id = await state.runs.submit(
        conversation=conversation, device=device, client_msg_id=body.client_msg_id, text=body.text,
        model=body.model, web=body.web, attachment_ids=body.attachments)
    return {"message_id": message_id, "run_id": run_id}
