# gateway/tests/test_pki.py
import base64
import ipaddress
import stat
from datetime import timedelta

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

from sisyphos_gateway import pki


def csr_for(key, cn="ignored"):
    return (x509.CertificateSigningRequestBuilder()
            .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)]))
            .sign(key, hashes.SHA256()))


def pem(csr):
    return csr.public_bytes(serialization.Encoding.PEM)


def ips_of(cert):
    return cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value.get_values_for_type(
        x509.IPAddress)


def test_the_ca_is_a_self_signed_p256_ca_that_cannot_sign_sub_cas():
    key, cert = pki.create_ca()
    assert isinstance(key.curve, ec.SECP256R1)
    cert.verify_directly_issued_by(cert)
    constraints = cert.extensions.get_extension_for_class(x509.BasicConstraints)
    assert constraints.critical and constraints.value.ca and constraints.value.path_length == 0
    assert cert.extensions.get_extension_for_class(x509.KeyUsage).value.key_cert_sign
    assert cert.not_valid_after_utc - cert.not_valid_before_utc > timedelta(days=3640)


def test_the_server_certificate_carries_both_ips_and_is_issued_by_the_ca():
    ca_key, ca_cert = pki.create_ca()
    _, cert = pki.issue_server_cert(ca_key, ca_cert, ["203.0.113.10", "10.10.10.10"])
    cert.verify_directly_issued_by(ca_cert)
    assert ips_of(cert) == [ipaddress.ip_address("203.0.113.10"), ipaddress.ip_address("10.10.10.10")]
    assert cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value == x509.ExtendedKeyUsage(
        [ExtendedKeyUsageOID.SERVER_AUTH])
    assert not cert.extensions.get_extension_for_class(x509.BasicConstraints).value.ca
    with pytest.raises(pki.PkiError):
        pki.issue_server_cert(ca_key, ca_cert, [])


def test_the_enrollment_certificate_lives_ten_minutes():
    ca_key, ca_cert = pki.create_ca()
    _, cert = pki.issue_enroll_cert(ca_key, ca_cert, "10.10.10.10")
    cert.verify_directly_issued_by(ca_cert)
    assert ips_of(cert) == [ipaddress.ip_address("10.10.10.10")]
    assert cert.not_valid_after_utc - cert.not_valid_before_utc <= timedelta(minutes=15)


def test_a_device_certificate_takes_its_name_from_the_owner_not_the_csr():
    ca_key, ca_cert = pki.create_ca()
    csr = pki.validate_csr(pem(csr_for(ec.generate_private_key(ec.SECP256R1()), cn="admin")))
    cert = pki.issue_device_cert(ca_key, ca_cert, "pixel", csr)
    cert.verify_directly_issued_by(ca_cert)
    assert cert.subject.get_attributes_for_oid(NameOID.COMMON_NAME)[0].value == "pixel"
    assert cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value == x509.ExtendedKeyUsage(
        [ExtendedKeyUsageOID.CLIENT_AUTH])
    assert 0 < cert.serial_number < 2**127
    assert timedelta(days=725) < cert.not_valid_after_utc - cert.not_valid_before_utc < timedelta(days=735)
    with pytest.raises(pki.PkiError):
        pki.issue_device_cert(ca_key, ca_cert, "Bad Name", csr)


@pytest.mark.parametrize("make", [
    lambda: pem(csr_for(rsa.generate_private_key(public_exponent=65537, key_size=2048))),
    lambda: pem(csr_for(ec.generate_private_key(ec.SECP384R1()))),
    lambda: b"-----BEGIN CERTIFICATE REQUEST-----\nnot a csr\n-----END CERTIFICATE REQUEST-----\n",
    lambda: b"",
])
def test_csrs_with_the_wrong_key_or_shape_are_refused(make):
    with pytest.raises(pki.PkiError):
        pki.validate_csr(make())


def test_a_csr_with_a_broken_signature_is_refused():
    der = csr_for(ec.generate_private_key(ec.SECP256R1())).public_bytes(serialization.Encoding.DER)
    broken = bytearray(der)
    broken[-5] ^= 0x01  # inside the signature
    tampered = (b"-----BEGIN CERTIFICATE REQUEST-----\n" + base64.encodebytes(bytes(broken))
                + b"-----END CERTIFICATE REQUEST-----\n")
    with pytest.raises(pki.PkiError):
        pki.validate_csr(tampered)


def test_init_creates_a_verified_pki_with_strict_modes(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    assert pki.init_pki(paths, ["127.0.0.1"]) is True
    assert stat.S_IMODE(paths.root.stat().st_mode) == 0o700
    for private in (paths.ca_key, paths.server_key):
        assert stat.S_IMODE(private.stat().st_mode) == 0o600
    assert paths.server_chain.read_bytes() == paths.server_cert.read_bytes() + paths.ca_cert.read_bytes()
    pki.verify_pki(paths)
    assert [p.name for p in tmp_path.iterdir()] == ["pki"]  # no staging directory left behind


def test_init_keeps_a_valid_pki_and_stops_on_a_broken_one(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["127.0.0.1"])
    ca_before = paths.ca_cert.read_bytes()
    assert pki.init_pki(paths, ["127.0.0.1"]) is False
    assert paths.ca_cert.read_bytes() == ca_before
    paths.server_key.unlink()
    with pytest.raises(pki.PkiError, match="server.key"):
        pki.init_pki(paths, ["127.0.0.1"])


def test_a_failed_init_leaves_nothing(tmp_path, monkeypatch):
    def broken(*args, **kwargs):
        raise RuntimeError("disk full")

    monkeypatch.setattr(pki, "issue_server_cert", broken)
    with pytest.raises(RuntimeError):
        pki.init_pki(pki.PkiPaths(tmp_path / "pki"), ["127.0.0.1"])
    assert list(tmp_path.iterdir()) == []


def test_renewing_the_server_certificate_keeps_the_ca(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["203.0.113.10", "10.10.10.10"])
    ca_before = paths.ca_cert.read_bytes()
    pki.renew_server_cert(paths, ["198.51.100.7", "10.10.10.10"])
    assert paths.ca_cert.read_bytes() == ca_before
    server = x509.load_pem_x509_certificate(paths.server_cert.read_bytes())
    assert ips_of(server)[0] == ipaddress.ip_address("198.51.100.7")
    pki.verify_pki(paths)
    assert not list(paths.root.glob(".*.new"))


def test_a_device_name_with_a_trailing_newline_is_refused():
    ca_key, ca_cert = pki.create_ca()
    csr = pki.validate_csr(pem(csr_for(ec.generate_private_key(ec.SECP256R1()))))
    with pytest.raises(pki.PkiError):
        pki.issue_device_cert(ca_key, ca_cert, "a\n", csr)


def _init(tmp_path, ips=("203.0.113.10", "127.0.0.1")):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, list(ips))
    return paths


def test_a_mismatched_server_key_is_repaired_without_touching_the_ca(tmp_path):
    paths = _init(tmp_path)
    ca_before = paths.ca_cert.read_bytes()
    paths.server_key.unlink()
    pki.write_private(paths.server_key, pki.key_pem(ec.generate_private_key(ec.SECP256R1())))
    with pytest.raises(pki.PkiError, match="renew-server"):
        pki.verify_pki(paths)
    pki.verify_ca(paths)
    pki.renew_server_cert(paths, ["203.0.113.10", "127.0.0.1"])
    pki.verify_pki(paths)
    assert paths.ca_cert.read_bytes() == ca_before


def test_a_missing_server_certificate_is_repaired_by_renew(tmp_path):
    paths = _init(tmp_path)
    paths.server_cert.unlink()
    with pytest.raises(pki.PkiError, match="renew-server"):
        pki.verify_pki(paths)
    pki.renew_server_cert(paths, ["127.0.0.1"])
    pki.verify_pki(paths)


def test_an_expired_server_certificate_is_reported_and_repaired(tmp_path):
    from datetime import datetime, timezone
    paths = _init(tmp_path)
    ca_key, ca_cert = pki.load_ca(paths)
    old_key, old_cert = pki.issue_server_cert(ca_key, ca_cert, ["127.0.0.1"],
                                              now=datetime.now(timezone.utc) - timedelta(days=1000))
    for target in (paths.server_key, paths.server_cert, paths.server_chain):
        target.unlink()
    pki.write_private(paths.server_key, pki.key_pem(old_key))
    pki.write_public(paths.server_cert, pki.pem(old_cert))
    pki.write_public(paths.server_chain, pki.pem(old_cert) + pki.pem(ca_cert))
    with pytest.raises(pki.PkiError, match="renew-server"):
        pki.verify_pki(paths)
    pki.renew_server_cert(paths, ["127.0.0.1"])
    pki.verify_pki(paths)


def test_a_broken_ca_is_not_repairable_by_renew(tmp_path):
    paths = _init(tmp_path)
    paths.ca_key.chmod(0o644)
    with pytest.raises(pki.PkiError) as caught:
        pki.renew_server_cert(paths, ["127.0.0.1"])
    assert "renew-server" not in str(caught.value)


def test_server_ips_lists_the_certificate_addresses_in_order(tmp_path):
    paths = _init(tmp_path, ("203.0.113.10", "10.10.10.10"))
    assert pki.server_ips(paths) == ["203.0.113.10", "10.10.10.10"]
