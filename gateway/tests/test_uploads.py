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
    assert processed.meta == {"name": "r.pdf", "pages": 1, "no_text": False}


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
