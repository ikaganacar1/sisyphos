import io

import pytest
from PIL import Image

from sisyphos_gateway.errors import ApiError
from sisyphos_gateway.uploads import process


def jpeg_with_exif(size=(3000, 1000)) -> bytes:
    exif = Image.Exif()
    exif[0x010F] = "PhoneMaker"
    out = io.BytesIO()
    Image.new("RGB", size, "red").save(out, "JPEG", exif=exif)
    return out.getvalue()


def text_pdf(text: str) -> bytes:
    stream = f"BT /F1 18 Tf 20 100 Td ({text}) Tj ET".encode()
    objects = [
        b"<</Type/Catalog/Pages 2 0 R>>",
        b"<</Type/Pages/Kids[3 0 R]/Count 1>>",
        b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 144]/Contents 4 0 R/Resources<</Font<</F1 5 0 R>>>>>>",
        b"<</Length %d>>stream\n" % len(stream) + stream + b"\nendstream",
        b"<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>",
    ]
    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for number, body in enumerate(objects, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % number + body + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1)
    for offset in offsets:
        out += b"%010d 00000 n \n" % offset
    out += b"trailer<</Size %d/Root 1 0 R>>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, xref)
    return bytes(out)


def test_image_is_resized_reencoded_and_stripped():
    processed = process(jpeg_with_exif(), "image/jpeg", "a.jpg")
    assert (processed.kind, processed.mime) == ("image", "image/jpeg")
    with Image.open(io.BytesIO(processed.content)) as image:
        assert max(image.size) == 2048
        assert not image.getexif()


def test_png_is_converted_to_jpeg():
    out = io.BytesIO()
    Image.new("RGBA", (10, 10)).save(out, "PNG")
    assert process(out.getvalue(), "image/png", "a.png").mime == "image/jpeg"


def test_pdf_text_is_extracted():
    processed = process(text_pdf("Merhaba PDF"), "application/pdf", "r.pdf")
    assert processed.kind == "pdf"
    assert "Merhaba PDF" in processed.text
    assert processed.meta == {"name": "r.pdf", "pages": 1, "no_text": False, "truncated": False}


def test_text_file():
    processed = process("merhaba dünya".encode(), "text/plain; charset=utf-8", "n.txt")
    assert (processed.kind, processed.text) == ("text", "merhaba dünya")


def test_unknown_bytes_are_rejected():
    with pytest.raises(ApiError) as error:
        process(b"MZ\x90\x00binary", "application/octet-stream", "x.exe")
    assert (error.value.status, error.value.code) == (415, "unsupported_type")


def test_broken_image_is_rejected():
    with pytest.raises(ApiError) as error:
        process(b"\xff\xd8\xff" + b"0" * 64, "image/jpeg", "broken.jpg")
    assert error.value.code == "invalid_image"


def test_huge_pixel_count_is_rejected_before_decoding():
    out = io.BytesIO()
    Image.new("RGB", (8000, 6000), "white").save(out, "PNG")
    assert len(out.getvalue()) < 200_000
    with pytest.raises(ApiError) as error:
        process(out.getvalue(), "image/png", "big.png")
    assert (error.value.status, error.value.code) == (413, "image_too_large")


def blank_pdf(pages: int) -> bytes:
    import pypdf
    writer = pypdf.PdfWriter()
    for _ in range(pages):
        writer.add_blank_page(100, 100)
    out = io.BytesIO()
    writer.write(out)
    return out.getvalue()


def test_pdf_page_cap_sets_truncated():
    processed = process(blank_pdf(305), "application/pdf", "big.pdf")
    assert processed.meta["pages"] == 305
    assert processed.meta["truncated"] is True


def test_pdf_text_cap_sets_truncated(monkeypatch):
    monkeypatch.setattr("sisyphos_gateway.uploads.MAX_TEXT_CHARS", 5)
    processed = process(text_pdf("Merhaba PDF dunya"), "application/pdf", "r.pdf")
    assert processed.text == "Merhaba"[:5]
    assert processed.meta["truncated"] is True


def test_small_pdf_is_not_truncated():
    assert process(text_pdf("Merhaba"), "application/pdf", "r.pdf").meta["truncated"] is False


def test_encrypted_pdf_is_rejected():
    import pypdf
    writer = pypdf.PdfWriter()
    writer.add_blank_page(100, 100)
    writer.encrypt("secret")
    out = io.BytesIO()
    writer.write(out)
    with pytest.raises(ApiError) as error:
        process(out.getvalue(), "application/pdf", "s.pdf")
    assert (error.value.status, error.value.code) == (415, "encrypted_pdf")


def test_octet_stream_markdown_is_accepted_as_text():
    processed = process("# başlık".encode(), "application/octet-stream", "notes.md")
    assert (processed.kind, processed.text) == ("text", "# başlık")
    assert processed.meta["truncated"] is False
    assert process(b"a,b", "", "x.CSV").kind == "text"


def test_bom_is_stripped():
    assert process(b"\xef\xbb\xbfmerhaba", "text/plain", "n.txt").text == "merhaba"


def test_nul_beyond_first_8k_is_rejected():
    with pytest.raises(ApiError) as error:
        process(b"a" * 9000 + b"\x00", "text/plain", "n.txt")
    assert error.value.status == 415


def test_text_truncation_flag():
    processed = process(b"a" * 50_000, "text/plain", "n.txt")
    assert len(processed.text) == 40_000 and processed.meta["truncated"] is True


def test_octet_stream_with_unknown_extension_is_rejected():
    with pytest.raises(ApiError):
        process(b"hello", "application/octet-stream", "x.bin")
