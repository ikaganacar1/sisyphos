"""Sortable 26-character ids: 48-bit millisecond time + 80 random bits, Crockford base32.

Monotonic within the process: an id made in the same millisecond as the previous one (or after the clock stepped
back) is the previous value plus one, so ids sort in creation order. The phone orders messages by
(created_at, id), and a user message and its assistant message are created in the same millisecond.
"""

import os
import threading
import time

ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
_RANDOM_BITS = 80
_lock = threading.Lock()
_last = 0


def _encode(value: int) -> str:
    chars = []
    for _ in range(26):
        chars.append(ALPHABET[value & 31])
        value >>= 5
    return "".join(reversed(chars))


def new_id(now_ms: int | None = None) -> str:
    global _last
    millis = int(time.time() * 1000) if now_ms is None else now_ms
    with _lock:
        value = (millis << _RANDOM_BITS) | int.from_bytes(os.urandom(10), "big")
        if value <= _last:
            value = _last + 1
        _last = value
    return _encode(value)
