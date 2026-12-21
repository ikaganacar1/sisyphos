"""Validate uploads by content, not by declared type, and normalise them (spec §8)."""

import io
from dataclasses import dataclass

from PIL import Image, ImageOps
from pypdf import PdfReader

from .errors import ApiError

MAX_TEXT_CHARS = 40_000
MAX_IMAGE_EDGE = 2048
Image.MAX_IMAGE_PIXELS = 50_000_000


@dataclass(frozen=True)
class Processed:
    kind: str
    mime: str
    content: bytes
    text: str | None
    meta: dict


def sniff(data: bytes, declared: str) -> str:
    if data.startswith(b"\xff\xd8\xff") or data.startswith(b"\x89PNG\r\n\x1a\n") or (
            data[:4] == b"RIFF" and data[8:12] == b"WEBP"):
        return "image"
    if data.startswith(b"%PDF-"):
        return "pdf"
    if declared in ("text/plain", "text/markdown") and b"\x00" not in data[:8192]:
        return "text"
    raise ApiError(415, "unsupported_type", "Bu dosya türü desteklenmiyor. Fotoğraf, PDF ya da metin gönderin.")


def process(data: bytes, declared_mime: str, filename: str) -> Processed:
    kind = sniff(data, declared_mime.split(";")[0].strip().lower())
    if kind == "image":
        return _image(data, filename)
    if kind == "pdf":
        return _pdf(data, filename)
    return _text(data, filename)


def _image(data: bytes, filename: str) -> Processed:
    try:
        with Image.open(io.BytesIO(data)) as source:
            source.load()
            image = ImageOps.exif_transpose(source).convert("RGB")
    except (OSError, Image.DecompressionBombError) as exc:
        raise ApiError(415, "invalid_image", "Görsel okunamadı.") from exc
    image.thumbnail((MAX_IMAGE_EDGE, MAX_IMAGE_EDGE))
    out = io.BytesIO()
    image.save(out, "JPEG", quality=85, exif=b"")  # explicit empty EXIF: metadata is dropped
    return Processed("image", "image/jpeg", out.getvalue(), None,
                     {"name": filename, "width": image.width, "height": image.height})


def _pdf(data: bytes, filename: str) -> Processed:
    try:
        pages = [page.extract_text() or "" for page in PdfReader(io.BytesIO(data)).pages]
    except Exception as exc:  # pypdf raises many unrelated types for malformed files
        raise ApiError(415, "invalid_pdf", "PDF okunamadı.") from exc
    text = "\n\n".join(page.strip() for page in pages if page.strip())[:MAX_TEXT_CHARS]
    return Processed("pdf", "application/pdf", data, text, {"name": filename, "pages": len(pages), "no_text": not text})


def _text(data: bytes, filename: str) -> Processed:
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ApiError(415, "invalid_text", "Metin dosyası UTF-8 değil.") from exc
    return Processed("text", "text/plain", data, text[:MAX_TEXT_CHARS], {"name": filename})
