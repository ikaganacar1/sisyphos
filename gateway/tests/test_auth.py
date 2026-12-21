import httpx
import pytest

from sisyphos_gateway.auth import DeviceAuth, fingerprint_from_header
from sisyphos_gateway.errors import ApiError
from sisyphos_gateway.store import Store
from tests.certs import auth_headers, make_cert


def test_fingerprint_round_trip():
    cert = make_cert()
    assert fingerprint_from_header(cert["header"]) == cert["sha256"]


def test_fingerprint_rejects_garbage():
    assert fingerprint_from_header("not-a-certificate") is None
    assert fingerprint_from_header(None) is None


@pytest.fixture
def setup(tmp_path):
    store = Store(tmp_path / "db.sqlite")
    cert = make_cert()
    store.add_device("pixel", cert["sha256"], cert["serial"])
    return store, DeviceAuth(store, cache_seconds=0), cert


def test_known_device_is_authenticated(setup):
    _, auth, cert = setup
    assert auth.authenticate(httpx.Headers(auth_headers(cert)))["name"] == "pixel"


def test_unverified_certificate_is_rejected(setup):
    _, auth, cert = setup
    with pytest.raises(ApiError) as error:
        auth.authenticate(httpx.Headers({"X-Client-Verify": "FAILED:expired", "X-Client-Cert": cert["header"]}))
    assert error.value.status == 401


def test_unknown_device_is_rejected(setup):
    _, auth, _ = setup
    with pytest.raises(ApiError) as error:
        auth.authenticate(httpx.Headers(auth_headers(make_cert("stranger"))))
    assert (error.value.status, error.value.code) == (401, "unauthorized")


def test_revoked_device_is_forbidden(setup):
    store, auth, cert = setup
    store.revoke_device("pixel")
    with pytest.raises(ApiError) as error:
        auth.authenticate(httpx.Headers(auth_headers(cert)))
    assert (error.value.status, error.value.code) == (403, "device_revoked")
    assert auth.is_revoked(cert["sha256"]) is True


def test_cache_expires_with_the_clock(tmp_path):
    store = Store(tmp_path / "db.sqlite")
    cert = make_cert()
    store.add_device("pixel", cert["sha256"], cert["serial"])
    now = [100.0]
    auth = DeviceAuth(store, cache_seconds=5, clock=lambda: now[0])
    headers = httpx.Headers(auth_headers(cert))
    assert auth.authenticate(headers)["name"] == "pixel"
    store.revoke_device("pixel")
    now[0] = 101.0
    assert auth.authenticate(headers)["name"] == "pixel"
    now[0] = 106.0
    with pytest.raises(ApiError) as error:
        auth.authenticate(headers)
    assert (error.value.status, error.value.code) == (403, "device_revoked")


def test_missing_headers_are_rejected(setup):
    _, auth, cert = setup
    with pytest.raises(ApiError) as error:
        auth.authenticate(httpx.Headers({"X-Client-Cert": cert["header"]}))
    assert error.value.status == 401
    with pytest.raises(ApiError) as error:
        auth.authenticate(httpx.Headers({"X-Client-Verify": "SUCCESS"}))
    assert error.value.status == 401


def test_missing_or_unknown_fingerprint_counts_as_revoked(setup):
    _, auth, _ = setup
    assert auth.is_revoked(None) is True
    assert auth.is_revoked("00" * 32) is True


def test_cache_is_bounded(tmp_path):
    store = Store(tmp_path / "db.sqlite")
    now = [0.0]
    auth = DeviceAuth(store, cache_seconds=5, clock=lambda: now[0])
    for index in range(300):
        auth._device(f"{index:064x}")
    now[0] = 10.0  # everything cached so far has expired
    auth._device("f" * 64)
    assert len(auth._cache) <= 256
    assert "f" * 64 in auth._cache


def test_cache_is_cleared_when_nothing_has_expired(tmp_path):
    store = Store(tmp_path / "db.sqlite")
    auth = DeviceAuth(store, cache_seconds=1000, clock=lambda: 0.0)
    for index in range(1000):
        auth._device(f"{index:064x}")
    assert len(auth._cache) <= 256
