"""Markdown to what is read aloud, and that a piece once given out never changes."""

import pytest

from sisyphos_gateway.speechtext import LATER, LONGEST, pieces

ANSWER = """## Wi-Fi kartı

Kart **kapalı** görünüyor. Sürücü 9. ayın başından beri yanıt vermiyor [1], büyük olasılıkla `ath12k` yüzünden! Bak:

1. Önce [günlüğe](https://example.org/a.b?c=1) bak.
2. Sonra yeniden başlat ⚠️

```bash
sudo reboot. Sakın hemen yapma. Tamam mı?
```

| Ad | Değer |
|---|---|
| a. B | c |

---

> Dr. Ada'nın notu: sıcaklık 17 °C, saat 19.30'da ölçüldü. Kaynak: https://example.org/x. Başka sorun yok
"""


def said(text, done=True):
    return " ".join(pieces(text, done))


def test_reads_the_words_and_says_what_stays_on_the_screen():
    assert said(ANSWER) == (
        "Wi-Fi kartı. Kart kapalı görünüyor. Sürücü 9. ayın başından beri yanıt vermiyor, büyük olasılıkla ath12k yüzünden! "
        "Bak: Önce günlüğe bak. Sonra yeniden başlat. Kod ekranda. Tablo ekranda. "
        "Dr. Ada'nın notu: sıcaklık 17 °C, saat 19.30'da ölçüldü. Kaynak: Başka sorun yok.")


@pytest.mark.parametrize("text,expected", [
    ("", ""), ("   \n\n", ""), ("---", ""), ("⚠️ [1]", ""), ("https://example.org", ""),
    ("Bitti", "Bitti."), ("*Belki* _de_ snake_case değil", "Belki de snake_case değil."),
    ("- [x] süt al\n- ekmek al", "süt al. ekmek al."),
    ("$$\nx^2 = 4\n$$\nBitti.", "Formül ekranda. Bitti."), ("$$x^2$$\nBitti.", "Formül ekranda. Bitti."),
    ("\\[ x^2\n= 4 \\]\nBitti.", "Formül ekranda. Bitti."),
    ("```\na\n```\n```\nb\n```", "Kod ekranda."),
    ("~~~\n```\nmetin. Metin\n~~~\nBitti.", "Kod ekranda. Bitti."),
    ("Bitmemiş:\n```py\nx = 1", "Bitmemiş: Kod ekranda."),
])
def test_small_cases(text, expected):
    assert said(text) == expected


def test_the_first_piece_is_short_and_the_later_ones_are_not():
    parts = pieces("Bu ilk cümle, hemen okunmaya başlayabilsin diye yeterince uzun. " + "Kısa bir cümle daha var. " * 20, True)
    assert parts[0].endswith("yeterince uzun.")
    assert all(LATER <= len(part) < LATER + 40 for part in parts[1:-1])


def test_a_text_without_sentence_ends_is_cut_at_spaces():
    parts = pieces("kelime " * 300, True)
    assert all(len(part) <= LONGEST + LATER for part in parts) and "".join(parts).count("kelime") == 300
    assert pieces("x" * 1000, True) and all(len(part) <= LONGEST + 1 for part in pieces("x" * 1000, True))


@pytest.mark.parametrize("text", [ANSWER, ANSWER.replace("\n", "\n\n"), "a. b. C? D! " * 60, "kelime " * 300, "```\n" * 5 + "Son. Söz", "$$\nx. Y\n$$\nSon. Söz. Bitti",
                                  "Satır **kalın. İki** cümle [bağ. Lantı](https://x.y/z. a) sonu. Evet."])
def test_a_piece_never_changes_while_the_answer_grows(text):
    final = pieces(text, True)
    for length in range(len(text) + 1):
        now = pieces(text[:length], False)
        assert now == final[:len(now)], repr(text[:length][-40:])


def test_the_first_sentence_is_ready_as_soon_as_the_next_one_begins():
    first = "Kart kapalı görünüyor ve sürücü yanıt vermiyor."
    assert pieces(first, False) == [] and pieces(first + " S", False) == [first]
