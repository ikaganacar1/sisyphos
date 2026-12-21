import os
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
