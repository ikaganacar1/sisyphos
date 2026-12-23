import io

import pytest
from PIL import Image

from sisyphos_gateway import uploads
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


# PDFs are read by the sandboxed child (G4)

import asyncio
import io as _io
import sys
import threading
import time
from types import SimpleNamespace

from sisyphos_gateway import extract as extract_module
from sisyphos_gateway import reader, uploads


def test_a_pdf_is_read_in_a_child_process_not_in_the_gateway(monkeypatch):
    started = []
    real = asyncio.create_subprocess_exec

    async def spy(*args, **kwargs):
        started.append(args[1:])
        return await real(*args, **kwargs)

    monkeypatch.setattr(reader.asyncio, "create_subprocess_exec", spy)
    processed = process(text_pdf("Merhaba PDF"), "application/pdf", "r.pdf")
    assert "Merhaba PDF" in processed.text
    assert len(started) == 1 and started[0][-2:] == (extract_module.KIND_UPLOAD_PDF, "")


def test_the_childs_pdf_results_keep_the_upload_semantics():
    scanned = process(blank_pdf(2), "application/pdf", "scan.pdf")
    assert (scanned.text, scanned.meta) == ("", {"name": "scan.pdf", "pages": 2, "no_text": True, "truncated": False})
    long_text = process(text_pdf("a" * 45_000), "application/pdf", "long.pdf")
    assert len(long_text.text) == 40_000 and long_text.meta["truncated"] is True
    many = process(blank_pdf(305), "application/pdf", "many.pdf")
    assert many.meta["pages"] == 305 and many.meta["truncated"] is True


def test_the_original_pdf_bytes_are_what_is_stored():
    data = text_pdf("Merhaba")
    assert process(data, "application/pdf", "r.pdf").content == data


def test_an_unreadable_pdf_is_invalid_pdf():
    with pytest.raises(ApiError) as error:
        process(b"%PDF-1.4\nthis is not a pdf at all", "application/pdf", "x.pdf")
    assert (error.value.status, error.value.code, error.value.message) == (415, "invalid_pdf", "PDF okunamadı.")


def test_a_pdf_that_cannot_be_read_in_time_is_killed_and_reported(monkeypatch):
    monkeypatch.setenv("SISYPHOS_EXTRACT_SELFTEST", "1")
    monkeypatch.setattr(uploads, "PDF_KIND", "selftest-sleep")  # a child that never answers
    monkeypatch.setattr(uploads, "PDF_TIMEOUT_SECONDS", 1.0)
    started = time.monotonic()
    with pytest.raises(ApiError) as error:
        process(text_pdf("x"), "application/pdf", "x.pdf")
    assert time.monotonic() - started < 8
    assert (error.value.status, error.value.code) == (415, "invalid_pdf")
    assert error.value.message == "PDF çok karmaşık olduğu için okunamadı."


class FakePage:
    def __init__(self, text, clock=None, cost=0.0):
        self._text, self._clock, self._cost = text, clock, cost

    def extract_text(self):
        if self._clock is not None:
            self._clock.now += self._cost
        return self._text


class Clock:
    now = 0.0

    def __call__(self):
        return self.now


def test_the_soft_limit_stops_between_pages_and_marks_truncated():
    clock = Clock()
    reader_ = SimpleNamespace(pages=[FakePage(f"sayfa {n}", clock, cost=6.0) for n in range(10)])
    result = extract_module.read_upload_pdf(reader_, clock)
    assert result["pages"] == 10 and result["truncated"] is True and result["no_text"] is False
    assert result["text"] == "sayfa 0\n\nsayfa 1\n\nsayfa 2"  # 6 s a page: the 15 s deadline passes after page 3
    fast = extract_module.read_upload_pdf(SimpleNamespace(pages=[FakePage("a"), FakePage("b")]), clock)
    assert fast == {"title": None, "published": None, "pages": 2, "text": "a\n\nb", "truncated": False,
                    "no_text": False}


def test_the_child_gets_a_longer_cpu_limit_for_uploads_only():
    assert extract_module.cpu_limit(extract_module.KIND_UPLOAD_PDF) == 22
    for kind in ("pdf", "html", "text", "selftest-sleep"):
        assert extract_module.cpu_limit(kind) == 10
    calls = []
    import resource
    monkeypatched = pytest.MonkeyPatch()
    try:
        monkeypatched.setattr(resource, "setrlimit", lambda which, value: calls.append((which, value)))
        monkeypatched.setattr(extract_module, "install_seccomp", lambda: True)
        monkeypatched.setattr(extract_module, "disable_network", lambda: None)
        monkeypatched.setattr(sys, "stdin", SimpleNamespace(buffer=_io.BytesIO(b"not a pdf")))
        extract_module.main([extract_module.KIND_UPLOAD_PDF, ""])
    finally:
        monkeypatched.undo()
    assert (resource.RLIMIT_CPU, (22, 22)) in calls


def test_pdf_children_run_at_most_four_at_once_and_may_return_a_big_result(monkeypatch):
    running = peak = 0
    lock = threading.Lock()
    seen = []

    async def fake_extract(kind, url, body, slots=None, **limits):
        nonlocal running, peak
        seen.append(limits)
        with lock:
            running += 1
            peak = max(peak, running)
        await asyncio.sleep(0.15)
        with lock:
            running -= 1
        return {"title": None, "published": None, "pages": 1, "text": "x", "truncated": False, "no_text": False}

    monkeypatch.setattr(reader, "extract", fake_extract)
    threads = [threading.Thread(target=process, args=(text_pdf("a"), "application/pdf", "r.pdf")) for _ in range(9)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert peak == uploads.PDF_SLOTS == 4
    assert all(item["max_output"] >= 40_000 * 12 for item in seen)  # 40,000 characters, each at most a surrogate pair
    assert all(item["timeout"] == uploads.PDF_TIMEOUT_SECONDS for item in seen)


def test_a_pdf_that_finds_no_free_slot_is_told_so_before_the_phone_gives_up(monkeypatch):
    assert uploads.PDF_WAIT_SECONDS + uploads.PDF_TIMEOUT_SECONDS < 30  # the phone's read timeout
    monkeypatch.setattr(uploads, "PDF_WAIT_SECONDS", 0.05)
    taken = [uploads._pdf_slots.acquire(blocking=False) for _ in range(uploads.PDF_SLOTS)]
    try:
        assert all(taken)
        with pytest.raises(ApiError) as error:
            uploads.process(b"%PDF-1.4", "application/pdf", "a.pdf")
        assert (error.value.status, error.value.code) == (503, "busy")
    finally:
        for _ in taken:
            uploads._pdf_slots.release()


def test_only_the_three_accepted_formats_are_ever_tried(monkeypatch):
    """A broken file that begins like a PNG must not go through Pillow's forty other readers."""
    tried = []
    real = Image.open
    monkeypatch.setattr(Image, "open", lambda file, mode="r", formats=None: tried.append(formats) or real(file, mode, formats))
    with pytest.raises(ApiError):
        process(b"\x89PNG\r\n\x1a\n" + b"\x00" * 64, "image/png", "a.png")
    assert tried == [("JPEG", "PNG", "WEBP")]


def test_a_phone_photo_with_a_second_picture_inside_is_still_a_photo():
    """Phones write such JPEGs (MPO): Pillow finds the second picture from inside its JPEG reader."""
    data = io.BytesIO()
    first, second = Image.new("RGB", (64, 48), "red"), Image.new("RGB", (32, 24), "blue")
    first.save(data, "MPO", save_all=True, append_images=[second])
    done = process(data.getvalue(), "image/jpeg", "a.jpg")
    assert (done.kind, done.meta["width"], done.meta["height"]) == ("image", 64, 48)
