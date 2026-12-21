import json
import os
import socket
import sys
import threading
import time
from types import SimpleNamespace

import pytest
from cryptography.hazmat.primitives.asymmetric import ec

from sisyphos_gateway import enroll, pair, pki
from sisyphos_gateway.store import Store


@pytest.fixture
def setup(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["203.0.113.10", "127.0.0.1"])
    ca_key, ca_cert = pki.load_ca(paths)
    return {"ca_key": ca_key, "ca_cert": ca_cert, "db": tmp_path / "state" / "gateway.sqlite"}


def add_in_thread(setup, name="pixel", answer=True, window=10.0):
    announced, ready, outcome = {}, threading.Event(), {}

    def announce(payload):
        announced.update(payload)
        ready.set()

    def run():
        outcome["ok"] = pair.run_add(name=name, ca_key=setup["ca_key"], ca_cert=setup["ca_cert"],
                                     enroll_ip="127.0.0.1", port=0, db=setup["db"], public="203.0.113.10:25565",
                                     lan="127.0.0.1:25565", window=window, announce=announce,
                                     approve_prompt=lambda prompt, timeout: answer)

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return thread, outcome, announced, ready


def test_add_pairs_a_device_and_records_its_fingerprint(setup):
    thread, outcome, payload, ready = add_in_thread(setup)
    assert ready.wait(10)
    assert payload["v"] == 1 and payload["public"] == "203.0.113.10:25565" and payload["name"] == "pixel"
    chain = enroll.enroll(payload, ec.generate_private_key(ec.SECP256R1()))
    thread.join(10)
    assert outcome["ok"] is True
    store = Store(setup["db"])
    device = store.device_by_fingerprint(pki.sha256_hex(chain[0]))
    store.close()
    assert device["name"] == "pixel" and device["serial"] == format(chain[0].serial_number, "x")


def test_the_owner_can_refuse(setup):
    thread, outcome, payload, ready = add_in_thread(setup, answer=False)
    assert ready.wait(10)
    with pytest.raises(pki.PkiError, match="403"):
        enroll.enroll(payload, ec.generate_private_key(ec.SECP256R1()))
    thread.join(10)
    assert outcome["ok"] is False
    store = Store(setup["db"])
    assert store.list_devices() == []
    store.close()


def test_an_active_name_is_refused_before_anything_listens(setup):
    store = Store(setup["db"])
    store.add_device("pixel", "ab" * 32, "1")
    store.close()
    thread, outcome, payload, ready = add_in_thread(setup)
    thread.join(10)
    assert outcome["ok"] is False and not ready.is_set()


def test_the_window_is_a_hard_limit(setup):
    started = time.monotonic()
    thread, outcome, payload, ready = add_in_thread(setup, window=1.0)
    assert ready.wait(10)
    thread.join(10)
    assert outcome["ok"] is False and time.monotonic() - started < 4


def test_the_worker_starts_isolated_from_the_callers_directory_and_environment(setup, monkeypatch):
    seen, real = {}, pair.subprocess.Popen

    def spy(args, **kwargs):
        seen.update(args=args, **kwargs)
        return real(args, **kwargs)

    monkeypatch.setattr(pair.subprocess, "Popen", spy)
    monkeypatch.setenv("PYTHONPATH", "/tmp/evil")
    monkeypatch.setenv("OPENSSL_CONF", "/tmp/evil.cnf")
    thread, outcome, payload, ready = add_in_thread(setup, window=1.0)
    thread.join(10)
    assert seen["args"][1:4] == ["-I", "-m", "sisyphos_gateway.enroll"] and seen["cwd"] == "/"
    assert set(seen["env"]) == {"PATH", "LC_ALL"}
    assert seen["stderr"] is pair.subprocess.DEVNULL and seen["start_new_session"] is True


def test_the_parent_does_not_trust_the_workers_csr_check(setup):
    answer = pair.answer_csr({"type": "csr", "csr": "garbage"}, name="pixel", ca_key=setup["ca_key"],
                             ca_cert=setup["ca_cert"], deadline=time.monotonic() + 10,
                             approve_prompt=lambda prompt, timeout: pytest.fail("must not ask"))
    assert answer == {"type": "reject"}


def test_an_answer_after_the_deadline_is_a_refusal(setup):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.x509.oid import NameOID
    csr = (x509.CertificateSigningRequestBuilder()
           .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "x")]))
           .sign(ec.generate_private_key(ec.SECP256R1()), hashes.SHA256()))
    message = {"type": "csr", "csr": csr.public_bytes(serialization.Encoding.PEM).decode()}

    def slow_yes(prompt, timeout):
        time.sleep(0.2)
        return True

    answer = pair.answer_csr(message, name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"],
                             deadline=time.monotonic() + 0.1, approve_prompt=slow_yes)
    assert answer == {"type": "reject"}


def test_ask_accepts_only_yes_and_times_out():
    read, write = os.pipe()
    os.write(write, b"e\n")
    assert pair.ask("?", 1.0, stream=os.fdopen(read)) is True
    read, write = os.pipe()
    assert pair.ask("?", 0.05, stream=os.fdopen(read)) is False
    read, write = os.pipe()
    os.write(write, b"\n")
    assert pair.ask("?", 1.0, stream=os.fdopen(read)) is False


def test_drop_privileges_sets_groups_then_gid_then_uid(monkeypatch):
    calls, ids = [], {"uid": 0, "gid": 0}
    monkeypatch.setattr(pair.pwd, "getpwnam", lambda user: SimpleNamespace(pw_uid=990, pw_gid=991))
    monkeypatch.setattr(pair.os, "geteuid", lambda: ids["uid"])
    monkeypatch.setattr(pair.os, "getuid", lambda: ids["uid"])
    monkeypatch.setattr(pair.os, "getgid", lambda: ids["gid"])
    monkeypatch.setattr(pair.os, "setgroups", lambda groups: calls.append(("groups", groups)))

    def setgid(gid):
        calls.append(("gid", gid))
        ids["gid"] = gid

    def setuid(uid):
        calls.append(("uid", uid))
        ids["uid"] = uid

    monkeypatch.setattr(pair.os, "setgid", setgid)
    monkeypatch.setattr(pair.os, "setuid", setuid)
    pair.drop_privileges("sisyphos")
    assert calls == [("groups", []), ("gid", 991), ("uid", 990)]


def test_drop_privileges_does_nothing_without_root(monkeypatch):
    monkeypatch.setattr(pair.os, "geteuid", lambda: 1000)
    monkeypatch.setattr(pair.pwd, "getpwnam", lambda user: pytest.fail("must not look the user up"))
    pair.drop_privileges("sisyphos")


def test_main_refuses_without_root(monkeypatch, capsys):
    monkeypatch.setattr(pair.os, "geteuid", lambda: 1000)
    assert pair.main(["list"]) == 1
    assert "sudo" in capsys.readouterr().err


def test_host_env_is_data_and_its_addresses_are_checked(tmp_path):
    env = tmp_path / "host.env"
    env.write_text('# comment\nPUBLIC_IP="203.0.113.10"\nLAN_IP=10.10.10.10\n\n')
    assert pair.read_host_env(env) == {"PUBLIC_IP": "203.0.113.10", "LAN_IP": "10.10.10.10"}
    env.write_text("PUBLIC_IP=$(touch /tmp/pwned)\n")
    with pytest.raises(SystemExit, match="PUBLIC_IP"):
        pair.read_host_env(env)


def test_ask_does_not_block_on_an_unfinished_line():
    read, write = os.pipe()
    os.write(write, b"e")  # no newline: the owner never pressed enter
    stream = os.fdopen(read)
    started = time.monotonic()
    try:
        assert pair.ask("?", 0.3, stream=stream) is False
        assert time.monotonic() - started < 1.0
    finally:
        stream.close()
        os.close(write)


READY = json.dumps({"type": "ready", "address": "127.0.0.1:1"})
FAKE_WORKER = (
    "import sys, time\n"
    "sys.stdin.readline()\n"
    "for line in {lines!r}:\n"
    "    text = 'a' * 2000000 if line == 'BIG' else '[' * 200000 if line == 'NEST' else line\n"
    "    sys.stdout.write(text + '\\n'); sys.stdout.flush()\n"
    "time.sleep(30)\n"
)


@pytest.mark.parametrize("lines, window", [
    (["[]"], 2.0),
    (["not json"], 2.0),
    ([READY, "BIG"], 2.0),
    ([READY, json.dumps({"type": "done", "enrolled": True, "delivered": True})], 2.0),
    ([READY, json.dumps({"type": "csr", "csr": "garbage"}), json.dumps({"type": "csr", "csr": "garbage"})], 2.0),
    ([READY], 1.0),
    ([READY, json.dumps({"type": "error", "code": "\x1b[2J pwned", "message": "\x1b[2J"})], 1.0),
    ([json.dumps({"type": "ready", "address": "not-an-ip:1"})], 2.0),
    ([json.dumps({"type": "ready", "address": "127.0.0.1:70000"})], 2.0),
    ([json.dumps({"type": "ready", "address": "6.6.6.6:1"})], 2.0),
    ([READY, "NEST"], 2.0),
])
def test_a_misbehaving_worker_is_refused_quietly_and_killed(setup, monkeypatch, capsys, lines, window):
    monkeypatch.setattr(pair, "worker_argv", lambda: [sys.executable, "-I", "-c", FAKE_WORKER.format(lines=lines)])
    started = time.monotonic()
    ok = pair.run_add(name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"], enroll_ip="127.0.0.1",
                      port=0, db=setup["db"], public="203.0.113.10:25565", lan="127.0.0.1:25565", window=window,
                      announce=lambda payload: None, approve_prompt=lambda prompt, timeout: True)
    assert ok is False
    assert time.monotonic() - started < window + 2
    captured = capsys.readouterr()
    assert "\x1b" not in captured.out + captured.err and "Traceback" not in captured.out + captured.err


def test_a_fixed_port_must_be_the_announced_port(setup, monkeypatch, capsys):
    lines = [json.dumps({"type": "ready", "address": "127.0.0.1:26000"})]
    monkeypatch.setattr(pair, "worker_argv", lambda: [sys.executable, "-I", "-c", FAKE_WORKER.format(lines=lines)])
    ok = pair.run_add(name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"], enroll_ip="127.0.0.1",
                      port=25999, db=setup["db"], public="p", lan="l", window=2.0,
                      announce=lambda payload: pytest.fail("must not announce"),
                      approve_prompt=lambda prompt, timeout: True)
    assert ok is False and "iletişim bozuldu" in capsys.readouterr().err


def test_a_busy_enrollment_port_is_explained(setup, capsys):
    with socket.socket() as holder:
        holder.bind(("127.0.0.1", 0))
        holder.listen()
        ok = pair.run_add(name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"], enroll_ip="127.0.0.1",
                          port=holder.getsockname()[1], db=setup["db"], public="p", lan="l", window=5.0,
                          announce=lambda payload: pytest.fail("must not announce"),
                          approve_prompt=lambda prompt, timeout: True)
    assert ok is False
    assert "meşgul" in capsys.readouterr().err


def test_show_qr_flushes_every_line(capsys, monkeypatch):
    flushed = []

    class Recorder:
        def write(self, text):
            return len(text)

        def flush(self):
            flushed.append(True)

    monkeypatch.setattr(sys, "stdout", Recorder())
    pair.show_qr({"v": 1}, with_json=True)
    assert len(flushed) >= 3  # the QR itself, the JSON line and the instruction line


def _valid_csr_pem() -> str:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    csr = x509.CertificateSigningRequestBuilder().subject_name(x509.Name([])).sign(
        ec.generate_private_key(ec.SECP256R1()), hashes.SHA256())
    return csr.public_bytes(serialization.Encoding.PEM).decode()


def test_a_worker_that_goes_silent_after_the_chain_leaves_an_uncertain_warning(setup, monkeypatch, capsys):
    script = (
        "import sys, json, time\n"
        "sys.stdin.readline()\n"
        "print(json.dumps({'type': 'ready', 'address': '127.0.0.1:1'}), flush=True)\n"
        "print(json.dumps({'type': 'csr', 'csr': %r}), flush=True)\n"
        "sys.stdin.readline()\n"
        "time.sleep(30)\n"
    )
    monkeypatch.setattr(pair, "worker_argv", lambda: [sys.executable, "-I", "-c", script % _valid_csr_pem()])
    ok = pair.run_add(name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"], enroll_ip="127.0.0.1",
                      port=0, db=setup["db"], public="p", lan="l", window=2.0, announce=lambda payload: None,
                      approve_prompt=lambda prompt, timeout: True)
    assert ok is False
    assert "belirsiz" in capsys.readouterr().err


def test_an_approval_that_lands_late_is_consistent_with_the_outcome(setup, capsys):
    outcome, ready, payload = {}, threading.Event(), {}

    def announce(data):
        payload.update(data)
        ready.set()

    def late_yes(prompt, timeout):
        time.sleep(0.8)
        return True

    def run():
        outcome["ok"] = pair.run_add(name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"],
                                     enroll_ip="127.0.0.1", port=0, db=setup["db"], public="p", lan="l",
                                     window=1.0, announce=announce, approve_prompt=late_yes)

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    assert ready.wait(10)
    try:
        enroll.enroll(payload, ec.generate_private_key(ec.SECP256R1()))
        enrolled = True
    except pki.PkiError:
        enrolled = False
    thread.join(10)
    err = capsys.readouterr().err
    assert outcome["ok"] is enrolled
    if outcome["ok"]:
        assert "belirsiz" not in err  # a completed enrollment never warns


def test_a_worker_that_is_not_delivered_to_leaves_a_warning(setup, monkeypatch, capsys):
    script = (
        "import sys, json, time\n"
        "sys.stdin.readline()\n"
        "print(json.dumps({'type': 'ready', 'address': '127.0.0.1:1'}), flush=True)\n"
        "print(json.dumps({'type': 'csr', 'csr': %r}), flush=True)\n"
        "sys.stdin.readline()\n"
        "print(json.dumps({'type': 'done', 'enrolled': True, 'delivered': False}), flush=True)\n"
        "time.sleep(30)\n"
    )
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    csr = x509.CertificateSigningRequestBuilder().subject_name(x509.Name([])).sign(
        ec.generate_private_key(ec.SECP256R1()), hashes.SHA256())
    csr_pem = csr.public_bytes(serialization.Encoding.PEM).decode()
    monkeypatch.setattr(pair, "worker_argv", lambda: [sys.executable, "-I", "-c", script % csr_pem])
    ok = pair.run_add(name="pixel", ca_key=setup["ca_key"], ca_cert=setup["ca_cert"], enroll_ip="127.0.0.1",
                      port=0, db=setup["db"], public="p", lan="l", window=5.0, announce=lambda payload: None,
                      approve_prompt=lambda prompt, timeout: True)
    assert ok is True
    assert "telefon" in capsys.readouterr().err


def test_init_end_to_end_without_root(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(pair.os, "geteuid", lambda: 0)
    monkeypatch.setattr(pair.resource, "setrlimit", lambda *args: None)
    base = ["--pki", str(tmp_path / "pki"), "--state", str(tmp_path / "state"),
            "--host-env", str(tmp_path / "missing.env")]
    paths = pki.PkiPaths(tmp_path / "pki")
    assert pair.main(base + ["init", "--public-ip", "203.0.113.10", "--lan-ip", "127.0.0.1"]) == 0
    ca_before = paths.ca_cert.read_bytes()
    capsys.readouterr()
    assert pair.main(base + ["init", "--public-ip", "203.0.113.10", "--lan-ip", "127.0.0.1"]) == 0
    assert paths.ca_cert.read_bytes() == ca_before
    assert "renew-server" not in capsys.readouterr().err
    assert pair.main(base + ["init", "--public-ip", "198.51.100.7", "--lan-ip", "127.0.0.1"]) == 0
    assert "renew-server" in capsys.readouterr().err
    assert pair.main(base + ["renew-server", "--public-ip", "198.51.100.7", "--lan-ip", "127.0.0.1"]) == 0
    assert pki.server_ips(paths)[0] == "198.51.100.7"
    assert paths.ca_cert.read_bytes() == ca_before
