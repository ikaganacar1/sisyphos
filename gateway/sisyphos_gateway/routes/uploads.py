import asyncio

from fastapi import APIRouter, Depends, UploadFile

from ..deps import app_state, current_device
from ..errors import ApiError
from ..ids import new_id
from ..uploads import process

router = APIRouter()
EXTENSIONS = {"image": "jpg", "pdf": "pdf", "text": "txt"}


@router.post("/uploads", status_code=201)
async def upload(file: UploadFile, state=Depends(app_state), device: dict = Depends(current_device)):
    limit = state.settings.max_upload_bytes
    data = await file.read(limit + 1)
    if len(data) > limit:
        raise ApiError(413, "too_large", f"Dosya {limit // (1024 * 1024)} MiB sınırını aşıyor.")
    processed = await asyncio.to_thread(process, data, file.content_type or "", file.filename or "dosya")
    upload_id = new_id()
    path = state.settings.uploads_dir / f"{upload_id}.{EXTENSIONS[processed.kind]}"
    await asyncio.to_thread(path.write_bytes, processed.content)
    state.store.add_upload(upload_id=upload_id, device_id=device["id"], kind=processed.kind, mime=processed.mime,
                           path=str(path), size=len(processed.content), text=processed.text, meta=processed.meta)
    return {"upload_id": upload_id, "kind": processed.kind, "pages": processed.meta.get("pages"),
            "chars": len(processed.text) if processed.text is not None else None}
