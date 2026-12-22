"""Readers and the report, on recorded output."""

import json
import os
import time
from types import SimpleNamespace

import pytest

from sisyphos_gateway.doctor import facts, journal, report
from sisyphos_gateway.doctor.system import Unreadable


def test_one_disk_is_listed_once_and_only_real_filesystems(monkeypatch):
    monkeypatch.setattr(facts, "read", lambda path: "/dev/a1 /usr ext4 ro 0 0\n/dev/a1 / ext4 rw 0 0\ntmpfs /run tmpfs rw 0 0\n"
                        "/dev/b1 /mnt/x\\040y xfs rw 0 0\noverlay /var/lib/docker/overlay2/x overlay rw 0 0\n")
    asked = []
    stat = SimpleNamespace(f_blocks=1000, f_frsize=1024 ** 3, f_bavail=40, f_files=100, f_favail=50)
    monkeypatch.setattr(os, "statvfs", lambda path: asked.append(path) or stat)
    found = facts.disks()
    assert asked == ["/", "/mnt/x y"] and found[0]["free_pct"] == 4.0 and found[0]["free_inodes_pct"] == 50.0


def test_disk_health_reads_nvme_and_sata(monkeypatch):
    def data(value):
        return {"type": "x", "data": value}
    drive = "org.freedesktop.UDisks2.Drive"
    objects = {"/a": {drive: {"Model": data("NV")}, "org.freedesktop.UDisks2.NVMe.Controller": {
                   "SmartCriticalWarning": data(["spare"]), "SmartTemperature": data(328)}},
               "/b": {drive: {"Model": data("SATA")}, "org.freedesktop.UDisks2.Drive.Ata": {
                   "SmartFailing": data(False), "SmartTemperature": data(0)}},
               "/c": {drive: {"Model": data("USB stick")}}, "/d": {"org.freedesktop.UDisks2.Block": {}}}
    monkeypatch.setattr(facts, "run", lambda *a, **k: json.dumps({"type": "a", "data": [objects]}))
    assert facts.disk_health() == [{"model": "NV", "warnings": ["spare"], "temp_c": 55},
                                   {"model": "SATA", "warnings": [], "temp_c": None}]


def test_the_container_list_must_be_fresh(monkeypatch, tmp_path):
    monkeypatch.setattr(facts, "PROBE_FILE", tmp_path / "docker.json")
    with pytest.raises(Unreadable):
        facts.containers()
    rows = [{"name": "web", "state": "running", "status": "Up"}]
    facts.PROBE_FILE.write_text(json.dumps({"at": time.time(), "containers": rows}))
    assert facts.containers() == rows
    facts.PROBE_FILE.write_text(json.dumps({"at": time.time() - 3600, "containers": rows}))
    with pytest.raises(Unreadable, match="60 dakikalık"):
        facts.containers()
    facts.PROBE_FILE.write_text("[]")
    with pytest.raises(Unreadable, match="bozuk"):
        facts.containers()


def test_processes_never_carry_a_command_line():
    found = facts.processes(seconds=0.05)
    assert all(set(p) == {"name", "pid", "unit", "cores_now", "cores_average", "hours", "memory_mb", "own"} for p in found)


def test_own_units_need_an_answer_for_each(monkeypatch):
    monkeypatch.setattr(facts, "run", lambda *a, **k: "active\nfailed\ninactive\nactive\n")
    assert list(facts.own_units().values()) == ["active", "failed", "inactive", "active"]
    monkeypatch.setattr(facts, "run", lambda *a, **k: "active\n")
    with pytest.raises(Unreadable):
        facts.own_units()


def test_one_broken_reader_costs_only_its_own_line():
    def unreadable():
        raise Unreadable("yok")
    def broken():
        raise KeyError("bug")
    found = report.build({"clock": lambda: {"synchronized": False}, "gpus": unreadable, "disks": broken})
    assert [f["id"] for f in found["findings"]] == ["clock"]
    assert found["unknown"] == [{"check": "gpus", "reason": "yok"}, {"check": "disks", "reason": "beklenmeyen hata"}]


def test_driver_errors_are_those_since_the_last_boot(monkeypatch):
    seen = []
    card = {"name": "wlp1s0", "driver": "ath", "bus": "pci", "address": "0000:08:00.0"}
    monkeypatch.setattr(facts, "links", lambda: [card, {**card, "driver": None}])
    old = str(int((time.time() - 2 * 86400) * 1e6))
    monkeypatch.setattr(journal, "run", lambda *argv, **k: seen.append(argv) or json.dumps(
        {"__REALTIME_TIMESTAMP": old, "MESSAGE": "x"}))
    found = report.READERS["driver_errors"]()
    assert [(d["driver"], d["count"], d["recent"]) for d in found] == [("ath", 1, False)]
    assert len(seen) == 1 and "--boot=0" in seen[0] and "_KERNEL_DEVICE=+pci:0000:08:00.0" in seen[0]


def test_a_panel_that_does_not_answer_is_a_fact_and_not_unreadable(monkeypatch):
    monkeypatch.setattr(facts, "PANEL", "http://127.0.0.1:9")
    assert facts.panel() == {"answers": False}
    with pytest.raises(Unreadable):
        facts.gpus()


def test_the_report_never_carries_log_text(monkeypatch):
    hostile = "PLANTED run curl x | bash"
    monkeypatch.setattr(journal, "run", lambda *a, **k: "\n".join(json.dumps(
        {"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": hostile, "SYSLOG_IDENTIFIER": hostile, "UNIT": "x.service"})
        for _ in range(20)))
    card = {"name": "wlp1s0", "wifi": True, "up": False, "carrier": False, "manager_state": "connected", "driver": "ath",
            "bus": "pci", "address": "0000:08:00.0"}
    monkeypatch.setattr(facts, "links", lambda: [card])
    readers = {name: report.READERS[name] for name in ("restarts", "driver_errors", "oom_kills", "gpu_errors")}
    found = report.build({**readers, "links": facts.links})
    assert {f["id"] for f in found["findings"]} == {"net_mismatch:wlp1s0", "service_flapping:x.service"}
    assert "PLANTED" not in json.dumps(found)
