"""Map the client certificate Nginx forwards to a paired device (spec §4.3)."""

import time
from urllib.parse import unquote

from cryptography import x509
from cryptography.hazmat.primitives import hashes

from .errors import ApiError


def fingerprint_from_header(value: str | None) -> str | None:
    if not value:
        return None
    try:
        certificate = x509.load_pem_x509_certificate(unquote(value).encode("ascii"))
    except (ValueError, UnicodeEncodeError):
        return None
    return certificate.fingerprint(hashes.SHA256()).hex()


CACHE_LIMIT = 256


class DeviceAuth:
    def __init__(self, store, cache_seconds: float = 5.0, clock=time.monotonic):
        self._store = store
        self._cache_seconds = cache_seconds
        self._clock = clock
        self._cache: dict[str, tuple[float, dict | None]] = {}

    def _device(self, fingerprint: str) -> dict | None:
        now = self._clock()
        hit = self._cache.get(fingerprint)
        if hit and hit[0] > now:
            return hit[1]
        device = self._store.device_by_fingerprint(fingerprint)
        if len(self._cache) > CACHE_LIMIT:
            self._cache = {key: entry for key, entry in self._cache.items() if entry[0] > now}
            if len(self._cache) > CACHE_LIMIT:
                self._cache.clear()
        self._cache[fingerprint] = (now + self._cache_seconds, device)
        return device

    def authenticate(self, headers) -> dict:
        if headers.get("x-client-verify") != "SUCCESS":
            raise ApiError(401, "unauthorized", "İstemci sertifikası doğrulanmadı.")
        fingerprint = fingerprint_from_header(headers.get("x-client-cert"))
        if fingerprint is None:
            raise ApiError(401, "unauthorized", "İstemci sertifikası okunamadı.")
        device = self._device(fingerprint)
        if device is None:
            raise ApiError(401, "unauthorized", "Bu cihaz eşleştirilmemiş.")
        if device["revoked_at"]:
            raise ApiError(403, "device_revoked", "Cihaz iptal edildi, yeniden eşleştirin.")
        return device

    def is_revoked(self, fingerprint: str | None) -> bool:
        device = self._device(fingerprint) if fingerprint else None
        return device is None or bool(device["revoked_at"])
