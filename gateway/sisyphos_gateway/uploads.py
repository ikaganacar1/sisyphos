"""Validate uploads by content, not by declared type, and normalise them (spec §8)."""

import io
from dataclasses import dataclass

from PIL import Image, ImageOps
from pypdf import PdfReader

from .errors import ApiError

MAX_TEXT_CHARS = 40_000
MAX_IMAGE_EDGE = 2048
MAX_IMAGE_PIXELS = 40_000_000
MAX_PDF_PAGES = 300
TEXT_EXTENSIONS = (".txt", ".md", ".markdown", ".csv", ".log", ".json")
Image.MAX_IMAGE_PIXELS = 50_000_000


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
        with Image.open(io.BytesIO(data)) as source:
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
    try:
        reader = PdfReader(io.BytesIO(data))
        if reader.is_encrypted and not reader.decrypt(""):
            raise ApiError(415, "encrypted_pdf", "Şifreli PDF okunamıyor.")
        total = len(reader.pages)
        parts, length, read = [], 0, 0
        for page in reader.pages:
            if read >= MAX_PDF_PAGES or length >= MAX_TEXT_CHARS:
                break
            read += 1
            piece = (page.extract_text() or "").strip()
            if piece:
                parts.append(piece)
                length += len(piece) + 2
    except ApiError:
        raise
    except Exception as exc:  # pypdf raises many unrelated types for malformed files
        raise ApiError(415, "invalid_pdf", "PDF okunamadı.") from exc
    joined = "\n\n".join(parts)
    truncated = read < total or len(joined) > MAX_TEXT_CHARS
    text = joined[:MAX_TEXT_CHARS]
    return Processed("pdf", "application/pdf", data, text,
                     {"name": filename, "pages": total, "no_text": not text, "truncated": truncated})


def _text(data: bytes, filename: str) -> Processed:
    try:
        text = data.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise ApiError(415, "invalid_text", "Metin dosyası UTF-8 değil.") from exc
    return Processed("text", "text/plain", data, text[:MAX_TEXT_CHARS],
                     {"name": filename, "truncated": len(text) > MAX_TEXT_CHARS})
