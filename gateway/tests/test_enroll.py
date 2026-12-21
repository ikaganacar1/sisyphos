# gateway/tests/test_enroll.py
import io
import json
import os
import socket
import subprocess
import sys
import threading
import time

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

from sisyphos_gateway import enroll, pki
from sisyphos_gateway.store import Store


@pytest.fixture
def ca():
    ca_key, ca_cert = pki.create_ca()
    key, cert = pki.issue_enroll_cert(ca_key, ca_cert, "127.0.0.1")
    return {"key": ca_key, "cert": cert, "ca": ca_cert, "enroll_key": key}


def context_for(ca, tmp_path):
    chain = tmp_path / "chain.pem"
    chain.write_bytes(pki.pem(ca["cert"]) + pki.pem(ca["ca"]))
    key = tmp_path / "key.pem"
    key.write_bytes(pki.key_pem(ca["enroll_key"]))
    return enroll.server_context(chain, key)


def start(ca, tmp_path, approve=None, window=5.0, token="t" * 43):
    approve = approve or (lambda csr: pki.pem(pki.issue_device_cert(ca["key"], ca["ca"], "phone", csr))
                          + pki.pem(ca["ca"]))
    server = enroll.EnrollServer(("127.0.0.1", 0), context_for(ca, tmp_path), token, approve,
                                 ca_pem=pki.pem(ca["ca"]), window_s=window)
    host, port = server.address
    outcome = {}
    thread = threading.Thread(target=lambda: outcome.setdefault("result", server.serve()), daemon=True)
    thread.start()
    payload = {"v": 1, "name": "phone", "enroll": f"{host}:{port}", "token": token,
               "ca_sha256": pki.sha256_hex(ca["ca"])}
    return server, thread, outcome, payload


def new_key():
    return ec.generate_private_key(ec.SECP256R1())


def test_a_device_enrolls_and_gets_a_chain_that_ends_in_the_pinned_ca(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    key = new_key()
    chain = enroll.enroll(payload, key)
    thread.join(5)
    assert not thread.is_alive() and outcome["result"] is not None
    chain[0].verify_directly_issued_by(ca["ca"])
    assert chain[0].public_key().public_numbers() == key.public_key().public_numbers()


def test_a_ca_that_does_not_match_the_qr_pin_is_refused_before_anything_is_sent(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    with pytest.raises(pki.PkiError):
        enroll.enroll({**payload, "ca_sha256": "0" * 64}, new_key())
    assert server.closed is False  # nothing reached /enroll
    server.closed = True
    thread.join(5)


def test_a_wrong_token_is_refused_and_five_close_the_listener(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    for attempt in range(5):
        with pytest.raises(pki.PkiError, match="403"):
            enroll.enroll({**payload, "token": f"wrong-{attempt}"}, new_key())
    thread.join(5)
    assert not thread.is_alive() and outcome["result"] is None


def test_a_bad_csr_does_not_spend_the_token(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    status, body = server.handle(payload["token"], "not a csr")
    assert status == 400 and body["error"] == "bad_csr"
    assert len(enroll.enroll(payload, new_key())) == 2
    thread.join(5)


def test_the_owner_saying_no_spends_the_token(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path, approve=lambda csr: None)
    with pytest.raises(pki.PkiError, match="403"):
        enroll.enroll(payload, new_key())
    thread.join(5)
    assert outcome["result"] is None
    assert server.handle(payload["token"], "x")[0] == 410


def test_a_silent_client_cannot_hold_the_listener_past_the_window(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path, window=1.0)
    host, port = server.address
    started = time.monotonic()
    with socket.create_connection((host, port)):  # connects and never starts TLS
        thread.join(5)
    assert not thread.is_alive() and time.monotonic() - started < 3


def test_unknown_paths_and_oversized_bodies(ca, tmp_path):
    import http.client
    import ssl
    server, thread, outcome, payload = start(ca, tmp_path)
    context = ssl.create_default_context(cadata=pki.pem(ca["ca"]).decode())
    host, port = server.address
    connection = http.client.HTTPSConnection(host, port, context=context, timeout=5)
    connection.request("GET", "/")
    assert connection.getresponse().status == 404
    connection.close()
    connection = http.client.HTTPSConnection(host, port, context=context, timeout=5)
    connection.putrequest("POST", "/enroll")
    connection.putheader("Content-Type", "application/json")
    connection.putheader("Content-Length", str(enroll.MAX_BODY_BYTES + 1))
    connection.endheaders()  # no body: the listener must refuse on the header alone, and an unread body would reset
    assert connection.getresponse().status == 413
    connection.close()
    server.closed = True
    thread.join(5)


def test_the_channel_times_out_and_detects_a_closed_peer():
    read, write = os.pipe()
    channel = enroll.Channel(read, write)
    channel.write({"type": "ping"})
    assert channel.read(1.0) == {"type": "ping"}
    assert channel.read(0.05) is None
    os.close(write)
    assert channel.read(1.0) is None
    os.close(read)


def spawn_worker(ca, tmp_path, name="phone", window=5.0, bind="127.0.0.1:0"):
    child = subprocess.Popen([sys.executable, "-m", "sisyphos_gateway.enroll", "worker"], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, bufsize=0)
    channel = enroll.Channel(child.stdout.fileno(), child.stdin.fileno())
    channel.write({"name": name, "db": str(tmp_path / "state" / "gateway.sqlite"), "bind": bind,
                   "token": "k" * 43, "chain": (pki.pem(ca["cert"]) + pki.pem(ca["ca"])).decode(),
                   "key": pki.key_pem(ca["enroll_key"]).decode(), "ca": pki.pem(ca["ca"]).decode(),
                   "window": window})
    return child, channel


def test_the_worker_forwards_the_csr_and_records_the_device_it_is_given(ca, tmp_path):
    child, channel = spawn_worker(ca, tmp_path)
    ready = channel.read(10)
    assert ready["type"] == "ready"
    payload = {"name": "phone", "enroll": ready["address"], "token": "k" * 43, "ca_sha256": pki.sha256_hex(ca["ca"])}
    result = {}
    phone = threading.Thread(target=lambda: result.setdefault("chain", enroll.enroll(payload, new_key())))
    phone.start()
    forwarded = channel.read(10)
    assert forwarded["type"] == "csr"
    csr = pki.validate_csr(forwarded["csr"].encode())
    cert = pki.issue_device_cert(ca["key"], ca["ca"], "phone", csr)
    channel.write({"type": "chain", "chain": (pki.pem(cert) + pki.pem(ca["ca"])).decode()})
    assert channel.read(10) == {"type": "done", "enrolled": True, "delivered": True}
    phone.join(10)
    assert child.wait(10) == 0
    assert pki.sha256_hex(result["chain"][0]) == pki.sha256_hex(cert)
    store = Store(tmp_path / "state" / "gateway.sqlite")
    assert store.device_by_fingerprint(pki.sha256_hex(cert))["name"] == "phone"
    store.close()


def test_the_worker_refuses_a_name_that_is_already_active(ca, tmp_path):
    store = Store(tmp_path / "state" / "gateway.sqlite")
    store.add_device("phone", "ab" * 32, "1")
    store.close()
    child, channel = spawn_worker(ca, tmp_path)
    message = channel.read(10)
    assert message == {"type": "error", "code": "name_active"}
    assert child.wait(10) != 0


def test_the_worker_reports_a_busy_port_as_a_code(ca, tmp_path):
    with socket.socket() as holder:
        holder.bind(("127.0.0.1", 0))
        holder.listen()
        child, channel = spawn_worker(ca, tmp_path, bind=f"127.0.0.1:{holder.getsockname()[1]}")
        message = channel.read(10)
        assert message == {"type": "error", "code": "port_busy"}
        assert child.wait(10) != 0


def test_the_client_reads_the_payload_from_stdin_and_writes_a_usable_identity(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    out = tmp_path / "id"
    assert enroll.main(["client", "--out", str(out)], stdin=io.StringIO(json.dumps(payload))) == 0
    thread.join(5)
    assert len(x509.load_pem_x509_certificates((out / "device.crt").read_bytes())) == 1
    assert (out / "device.key").stat().st_mode & 0o777 == 0o600
    assert (out / "ca.crt").read_bytes() == pki.pem(ca["ca"])


def test_a_write_to_a_pipe_nobody_reads_times_out(tmp_path):
    read, write = os.pipe()
    channel = enroll.Channel(read, write)
    big = {"type": "x", "pad": "a" * 65536}
    try:
        with pytest.raises(TimeoutError):
            for _ in range(100):
                started = time.monotonic()
                channel.write(big, timeout=0.2)
        assert time.monotonic() - started < 1.0
    finally:
        os.close(read)
        os.close(write)


def test_the_channel_rejects_malformed_and_oversized_messages():
    read, write = os.pipe()
    channel = enroll.Channel(read, write)
    try:
        os.write(write, b"not json\n")
        with pytest.raises(ValueError):
            channel.read(1.0)
        flood_read, flood_write = os.pipe()
        flood = threading.Thread(target=lambda: _flood(flood_write), daemon=True)
        flood.start()
        with pytest.raises(ValueError):
            enroll.Channel(flood_read, write).read(5.0)
        os.close(flood_read)  # the flooding thread then fails with a broken pipe and ends
        flood.join(5)
        assert not flood.is_alive()
        os.close(flood_write)
    finally:
        os.close(read)
        os.close(write)


def test_a_deeply_nested_message_is_a_value_error():
    read, write = os.pipe()
    sink_read, sink_write = os.pipe()
    channel = enroll.Channel(read, sink_write)
    writer = threading.Thread(target=lambda: os.write(write, b"[" * 200_000 + b"\n"), daemon=True)
    writer.start()
    try:
        with pytest.raises(ValueError, match="deeply nested"):
            channel.read(5.0)
    finally:
        writer.join(5)
        for descriptor in (read, write, sink_read, sink_write):
            os.close(descriptor)


def _flood(descriptor):
    try:
        while True:
            os.write(descriptor, b"a" * 65536)
    except OSError:
        pass


def test_a_dribbling_client_cannot_hold_the_listener(ca, tmp_path):
    import ssl
    token = "t" * 43
    approve = (lambda csr: pki.pem(pki.issue_device_cert(ca["key"], ca["ca"], "phone", csr)) + pki.pem(ca["ca"]))
    server = enroll.EnrollServer(("127.0.0.1", 0), context_for(ca, tmp_path), token, approve,
                                 ca_pem=pki.pem(ca["ca"]), window_s=8.0, request_budget_s=1.0)
    host, port = server.address
    outcome = {}
    thread = threading.Thread(target=lambda: outcome.setdefault("result", server.serve()), daemon=True)
    thread.start()
    stop = threading.Event()
    connected = threading.Event()

    def dribble():
        context = ssl.create_default_context(cadata=pki.pem(ca["ca"]).decode())
        try:
            with socket.create_connection((host, port), timeout=5) as raw:
                with context.wrap_socket(raw, server_hostname=host) as tls:
                    connected.set()
                    while not stop.is_set():
                        tls.sendall(b"P")
                        stop.wait(0.3)
        except OSError:
            pass  # cut by the listener, as expected

    dribbler = threading.Thread(target=dribble, daemon=True)
    started = time.monotonic()
    dribbler.start()
    try:
        assert connected.wait(5)
        time.sleep(0.1)
        payload = {"name": "phone", "enroll": f"{host}:{port}", "token": token, "ca_sha256": pki.sha256_hex(ca["ca"])}
        assert len(enroll.enroll(payload, new_key())) == 2
        thread.join(5)
        assert not thread.is_alive() and outcome["result"] is not None
        assert time.monotonic() - started < 5
    finally:
        stop.set()
        dribbler.join(5)
        server.closed = True
        thread.join(5)


def test_delivery_is_recorded_after_the_reply_is_written(ca, tmp_path):
    server, thread, outcome, payload = start(ca, tmp_path)
    assert server.delivered is False
    enroll.enroll(payload, new_key())
    thread.join(5)
    assert server.delivered is True


def test_a_chain_for_a_different_key_is_refused_by_the_client(ca, tmp_path):
    other = new_key()

    def approve(csr):
        csr_other = (x509.CertificateSigningRequestBuilder()
                     .subject_name(x509.Name([])).sign(other, hashes.SHA256()))
        return pki.pem(pki.issue_device_cert(ca["key"], ca["ca"], "phone", csr_other)) + pki.pem(ca["ca"])

    server, thread, outcome, payload = start(ca, tmp_path, approve=approve)
    with pytest.raises(pki.PkiError):
        enroll.enroll(payload, new_key())
    thread.join(5)
    server, thread, outcome, payload = start(ca, tmp_path, approve=approve)
    out = tmp_path / "id"
    try:
        result = enroll.main(["client", "--out", str(out)], stdin=io.StringIO(json.dumps(payload)))
    except pki.PkiError:
        result = 1
    thread.join(5)
    assert result != 0 and not out.exists()


def test_an_oversized_response_is_refused(ca, tmp_path):
    big = pki.pem(ca["ca"]) * 400  # well over 64 KiB
    server, thread, outcome, payload = start(ca, tmp_path, approve=lambda csr: big)
    with pytest.raises(pki.PkiError, match="too large"):
        enroll.enroll(payload, new_key())
    thread.join(5)
