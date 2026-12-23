"""Validate uploads by content, not by declared type, and normalise them (spec §8)."""

import asyncio
import io
import logging
import threading
from dataclasses import dataclass

from PIL import Image, ImageOps

from . import reader
from .errors import ApiError
from .extract import KIND_UPLOAD_PDF

MAX_TEXT_CHARS = 40_000
MAX_IMAGE_EDGE = 2048
MAX_IMAGE_PIXELS = 40_000_000
PDF_KIND = KIND_UPLOAD_PDF
# The child checks its own 15 s between pages; this is the kill for a page that never ends. The phone gives up after
# 30 s without an answer, so both stay below that.
PDF_TIMEOUT_SECONDS = 22.0
PDF_MAX_OUTPUT = MAX_TEXT_CHARS * 12 + 4096  # `ensure_ascii` JSON: a surrogate pair takes 12 bytes
PDF_SLOTS = 4  # children at once
PDF_WAIT_SECONDS = 5.0  # for a free slot; with the time limit above still under the phone's 30 s
IMAGE_FORMATS = ("JPEG", "PNG", "WEBP")  # what sniff() lets through; Pillow would also try forty others
TEXT_EXTENSIONS = (".txt", ".md", ".markdown", ".csv", ".log", ".json")
Image.MAX_IMAGE_PIXELS = 50_000_000
LOG = logging.getLogger(__name__)
_pdf_slots = threading.BoundedSemaphore(PDF_SLOTS)


@dataclass(frozen=True)
class Processed:
    kind: str
    mime: str
    content: bytes
    text: str | None
    meta: dict


def sniff(data: bytes, declared: str, filename: str = "") -> str:
    if data.startswith(b"\xff\xd8\xff") or data.startswith(b"\x89PNG\r\n\x1a\n") or (
            data[:4] == b"RIFF" and data[8:12] == b"WEBP"):
        return "image"
    if data.startswith(b"%PDF-"):
        return "pdf"
    textual = declared.startswith("text/") or (
        declared in ("application/octet-stream", "") and filename.lower().endswith(TEXT_EXTENSIONS))
    if textual and b"\x00" not in data:
        try:
            data.decode("utf-8-sig")
        except UnicodeDecodeError:
            raise ApiError(415, "invalid_text", "Metin dosyası UTF-8 değil.") from None
        return "text"
    raise ApiError(415, "unsupported_type", "Bu dosya türü desteklenmiyor. Fotoğraf, PDF ya da metin gönderin.")


def process(data: bytes, declared_mime: str, filename: str) -> Processed:
    kind = sniff(data, declared_mime.split(";")[0].strip().lower(), filename)
    if kind == "image":
        return _image(data, filename)
    if kind == "pdf":
        return _pdf(data, filename)
    return _text(data, filename)


def _image(data: bytes, filename: str) -> Processed:
    try:
        with Image.open(io.BytesIO(data), formats=IMAGE_FORMATS) as source:
            if source.width * source.height > MAX_IMAGE_PIXELS:
                raise ApiError(413, "image_too_large", "Görsel çok büyük (en fazla 40 megapiksel).")
            if source.format == "JPEG":
                source.draft("RGB", (MAX_IMAGE_EDGE, MAX_IMAGE_EDGE))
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
    """The text comes from the sandboxed extractor child (seccomp, rlimits, killable), never from this process.

    Blocking: call it from a worker thread (the upload route does), not from inside a running event loop.
    """
    result = _read_pdf(data)
    total, text = result.get("pages"), result.get("text")
    if not isinstance(total, int) or not isinstance(text, str):
        raise ApiError(415, "invalid_pdf", "PDF okunamadı.")
    return Processed("pdf", "application/pdf", data, text[:MAX_TEXT_CHARS],
                     {"name": filename, "pages": total, "no_text": not text,
                      "truncated": bool(result.get("truncated")) or len(text) > MAX_TEXT_CHARS})


def _read_pdf(data: bytes) -> dict:
    if not _pdf_slots.acquire(timeout=PDF_WAIT_SECONDS):
        raise ApiError(503, "busy", "Şu anda başka PDF'ler okunuyor. Biraz sonra yeniden deneyin.")
    try:
        return asyncio.run(reader.extract(PDF_KIND, "", data, timeout=PDF_TIMEOUT_SECONDS, max_output=PDF_MAX_OUTPUT))
    except reader.ReadError as exc:
        if exc.code == "encrypted_pdf":
            raise ApiError(415, "encrypted_pdf", "Şifreli PDF okunamıyor.") from None
        if exc.code == "timeout":
            raise ApiError(415, "invalid_pdf", "PDF çok karmaşık olduğu için okunamadı.") from None
        if exc.code == "sandbox_failed":
            LOG.error("the extractor sandbox could not be set up; uploaded PDFs cannot be read")
            raise ApiError(500, "internal_error", "Sunucuda beklenmeyen bir hata oluştu.") from None
        LOG.info("uploaded pdf could not be read: %s", exc)
        raise ApiError(415, "invalid_pdf", "PDF okunamadı.") from None
    finally:
        _pdf_slots.release()


def _text(data: bytes, filename: str) -> Processed:
    try:
        text = data.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise ApiError(415, "invalid_text", "Metin dosyası UTF-8 değil.") from exc
    return Processed("text", "text/plain", data, text[:MAX_TEXT_CHARS],
                     {"name": filename, "truncated": len(text) > MAX_TEXT_CHARS})
