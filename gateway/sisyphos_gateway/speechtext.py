"""An answer as it is read aloud (voice design §3.3): markdown in, pieces of plain Turkish text out.

The pieces are prefix-stable: while an answer is still being written, pieces that were given out never change. The phone
asks for piece n and never has to look back.
"""

import re
import unicodedata

FIRST = 40   # the first piece ends at the first sentence end after this: the voice starts early
LATER = 160  # the later ones are longer: fewer requests, a steadier intonation
LONGEST = 400  # a "sentence" without an end is cut at a space

FORMULA = {"$$": "$$", "\\[": "\\]"}
LINE_START = re.compile(r"\s*(?:>\s*)*(?:#{1,6}\s+|[-*+]\s+(?:\[[ xX]\]\s+)?|\d{1,3}[.)]\s+)?")
RULE = re.compile(r"\s*([-*_=])(\s*\1){2,}\s*$")
IMAGE = re.compile(r"!\[[^\]]*\]\([^)]*\)")
LINK = re.compile(r"\[([^\]]+)\]\([^)]*\)")
CITATION = re.compile(r"\s?\[\d{1,3}(?:\s*,\s*\d{1,3})*\]")
ADDRESS = re.compile(r"(?:https?://|www\.)\S+")
MARKS = re.compile(r"[*`~#|]+|(?<!\w)_+|_+(?!\w)|\$+")
# The end of a sentence, then a space. "19. yüzyıl", "Dr. Ada" and "vb. ama" go on.
END = re.compile(r"(?<=[.!?…:])[\"'”’)*_]*\s+(?=[^\s])")
GOES_ON = re.compile(r"(?:\b\d{1,3}|\b(?:Dr|Prof|Doç|Av|St|No|vb|vs|vd|örn|bkz|yy|age|Sn|\w))\.$", re.I)


def pieces(text: str, done: bool) -> list[str]:
    """What can be read of `text` so far; `done` means nothing more will be added to it."""
    out: list[str] = []
    open_piece = ""
    for sentence in _sentences(text, done):
        open_piece = f"{open_piece} {sentence}" if open_piece else sentence
        if len(open_piece) >= (LATER if out else FIRST):
            out.append(open_piece)
            open_piece = ""
    if open_piece and done:
        out.append(open_piece)
    return out


def _sentences(text: str, done: bool):
    closing = ""  # what ends the code or formula block we are in
    told = ""     # the block that was just announced: the next one of its kind right after it is not announced again
    lines = text.split("\n")
    for number, line in enumerate(lines):
        whole = done or number < len(lines) - 1  # the last line may still grow
        bare = line.strip()
        if closing:
            if whole and (bare == closing or closing in FORMULA.values() and closing in bare):
                closing = ""
            continue
        kind = "Kod" if bare.startswith(("```", "~~~")) else "Tablo" if bare.startswith("|") else \
            "Formül" if bare.startswith(tuple(FORMULA)) else ""
        if kind:
            if not whole:
                return
            if told != kind:
                yield f"{kind} ekranda."
            told = kind
            if kind == "Kod":
                closing = bare[:3]
            elif kind == "Formül" and FORMULA[bare[:2]] not in bare[2:]:
                closing = FORMULA[bare[:2]]
            continue
        if whole and (not bare or RULE.match(line)):
            continue
        told = ""
        yield from _line(line, whole)


def _line(line: str, whole: bool):
    start = LINE_START.match(line).end()
    rest = line[start:]
    if not whole and not END.search(rest):
        return
    begin = 0
    for end in END.finditer(rest):
        if GOES_ON.search(rest[begin:end.start()]):
            continue
        yield from _spoken(rest[begin:end.start()])
        begin = end.end()
    if whole:
        yield from _spoken(rest[begin:])


def _is_picture(char: str) -> bool:
    return unicodedata.category(char) in ("So", "Sk", "Cf", "Cs", "Co", "Cn") or "\ufe00" <= char <= "\ufe0f"


def _spoken(raw: str):
    text = LINK.sub(r"\1", IMAGE.sub("", raw))
    text = MARKS.sub("", ADDRESS.sub("", CITATION.sub("", text)))
    text = "".join(c for c in text if c == "°" or not _is_picture(c))
    text = " ".join(text.replace("→", ",").split())
    if not any(c.isalnum() for c in text):
        return
    if text[-1] not in ".!?…:;,":
        text += "."
    while len(text) > LONGEST:
        cut = max(text.rfind(", ", 0, LONGEST) + 1, 0) or text.rfind(" ", 0, LONGEST)
        cut = cut if cut > 0 else LONGEST
        yield text[:cut].strip()
        text = text[cut:].strip()
    if text:
        yield text
