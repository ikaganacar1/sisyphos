"""Readers and the report, on recorded output."""

import json
import os
import subprocess
import sys
import threading
import time
from pathlib import Path
from types import SimpleNamespace

import pytest

from sisyphos_gateway.doctor import facts, journal, report
from sisyphos_gateway.doctor.system import TimedOut, Unreadable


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
    busy = subprocess.Popen([sys.executable, "-c", "while True: pass", "--password=hunter2"])
    try:
        found = facts.processes(seconds=0.4)
        kernel_name = Path(f"/proc/{busy.pid}/comm").read_text().strip()
    finally:
        busy.kill()
        busy.wait()
    assert [p["name"] for p in found if p["pid"] == busy.pid] == [kernel_name] and "hunter2" not in json.dumps(found)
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


def overview(**changes) -> dict:
    row = {"index": "0", "name": "RTX", "temperature": "86", "used": "1730", "total": "24576", "utilization": "[N/A]",
           "fan": "100", "slowed_s": 18.0}
    return {"gpus": [row], "active": [], "sampled_at": int(time.time()), **changes}


def test_gpu_numbers_come_from_the_panel(monkeypatch):
    monkeypatch.setattr(facts, "_panel", lambda path: overview())
    assert facts.gpus() == [{"index": "0", "name": "RTX", "temp_c": 86.0, "used_mb": 1730.0, "total_mb": 24576.0,
                             "load_pct": None, "fan_pct": 100.0, "slowed_s": 18.0}]


def test_a_panel_without_the_newer_numbers_still_gives_the_card(monkeypatch):
    old = overview()
    del old["gpus"][0]["fan"], old["gpus"][0]["slowed_s"]
    monkeypatch.setattr(facts, "_panel", lambda path: old)
    assert facts.gpus()[0]["slowed_s"] is None and facts.gpus()[0]["temp_c"] == 86.0


def stamp(hours_ago: float) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S%z", time.localtime(time.time() - hours_ago * 3600))


def test_the_gate_counts_the_last_day_and_gives_no_address(monkeypatch, tmp_path):
    monkeypatch.setattr(facts, "GATE_LOG", tmp_path / "access.log")
    with pytest.raises(Unreadable):
        facts.gate()
    (tmp_path / "access.log").write_text(
        f"{stamp(3)} 203.0.113.7 400 0.000 verify=-\n{stamp(2)} 203.0.113.7 400 0.000 verify=NONE\nbroken line\n"
        f'{stamp(1)} 198.51.100.2 "GET /api/v1/hello HTTP/1.1" 200 12 0.001 verify=SUCCESS\n'
        f"{stamp(0.5)} 203.0.113.9 400 0.000 verify=FAILED:certificate revoked\n")
    found = facts.gate()
    assert (found["refused"], found["sources"], found["answered"]) == (3, 2, 1) and found["last_device"]
    assert "203.0.113" not in json.dumps(found)
    # The day before the log was rotated is in the other file; older lines do not count.
    (tmp_path / "access.log.1").write_text(f"{stamp(30)} 203.0.113.1 400 0.000 verify=-\n{stamp(20)} 203.0.113.2 400 0.000 verify=-\n")
    assert facts.gate()["refused"] == 4


def test_a_flooded_gate_log_is_read_from_its_end(monkeypatch, tmp_path):
    monkeypatch.setattr(facts, "GATE_LOG", tmp_path / "access.log")
    line = f"{stamp(1)} 203.0.113.7 400 0.000 verify=-\n"
    monkeypatch.setattr(facts, "GATE_LOG_BYTES", len(line) * 10 + 5)
    (tmp_path / "access.log").write_text(line * 500)
    assert facts.gate()["refused"] == 10


@pytest.mark.parametrize("changes", [{"gpus": []}, {"sampled_at": int(time.time()) - 600}, {"sampled_at": None}])
def test_gpus_the_panel_cannot_read_are_unknown_and_not_fine(monkeypatch, changes):
    monkeypatch.setattr(facts, "_panel", lambda path: overview(**changes))  # nvidia-smi failed: the panel says []
    found = report.build({"gpus": facts.gpus})
    assert [u["check"] for u in found["unknown"]] == ["gpus"]


def test_cards_are_counted_on_the_bus_where_a_dead_one_still_shows(monkeypatch, tmp_path):
    monkeypatch.setattr(facts, "PCI_DEVICES", tmp_path / "pci")
    with pytest.raises(Unreadable):
        facts.gpu_slots()
    for name, vendor, kind in [("0000:01:00.0", "0x10de", "0x030000"), ("0000:01:00.1", "0x10de", "0x040300"),  # its sound
                               ("0000:0d:00.0", "0x10de", "0x030200"), ("0000:10:00.0", "0x1002", "0x030000")]:
        (tmp_path / "pci" / name).mkdir(parents=True)
        (tmp_path / "pci" / name / "vendor").write_text(vendor + "\n")
        (tmp_path / "pci" / name / "class").write_text(kind + "\n")
    assert facts.gpu_slots() == 2


def kernel(monkeypatch, *lines, seen=None):
    def fake(*argv, **_):
        if seen is not None:
            seen.append(argv)
        return "\n".join(json.dumps({"__REALTIME_TIMESTAMP": str(int(at * 1e6)), "MESSAGE": text, "SYSLOG_IDENTIFIER": "kernel"})
                         for at, text in lines)
    monkeypatch.setattr(journal, "run", fake)


def test_gpu_errors_are_counted_as_events_at_the_level_the_driver_uses(monkeypatch):
    seen, xid = [], "NVRM: Xid (PCI:0000:0d:00): 13, Graphics Exception: ESR 0x404000=0x80000002"
    kernel(monkeypatch, *[(1000.0, xid)] * 9, (1002.0, "NVRM: Xid (PCI:0000:0d:00): 13, pid=17, name=llama-server"),
           (5000.0, xid), (5001.0, "NVRM: Xid (PCI:0000:01:00): 79, GPU has fallen off the bus."), (5002.0, "usb 1-1: x"),
           seen=seen)
    assert report.READERS["gpu_errors"]() == {"incidents": 3, "codes": [13, 79], "last": journal.moment(5001)}
    assert "--priority=4" in seen[0] and "--since=-24h" in seen[0]  # the driver logs them as warnings


@pytest.mark.parametrize("name, line, counted", [
    ("oom_kills", "Out of memory: Killed process 123 (python3) total-vm:1kB", 1),
    ("oom_kills", "Memory cgroup out of memory: Killed process 9 (searxng) total-vm:1kB", 1),
    ("oom_kills", "oom_reaper: reaped process 9 (searxng)", 0),
    ("disk_errors", "blk_update_request: I/O error, dev sda, sector 5", 1),
    ("disk_errors", "EXT4-fs error (device nvme0n1p2): ext4_lookup:1", 1),
    ("disk_errors", "nvme nvme0: I/O tag 5 (0005) opcode 0x2 (I/O Cmd) QID 3 timeout, aborting req_op:READ(0) size:4096", 1),
    ("disk_errors", "nvme nvme0: controller is down; will reset: CSTS=0xffffffff, PCI_STATUS=0x10", 1),
    ("disk_errors", "ath12k_pci: fatal data error", 0)])
def test_kernel_lines_that_count(monkeypatch, name, line, counted):
    seen = []
    kernel(monkeypatch, (1000.0, line), seen=seen)
    assert report.READERS[name]() == counted
    # The NVMe driver writes its timeouts and resets as warnings; the kernel writes memory kills as errors.
    assert f"--priority={'4' if name == 'disk_errors' else '3'}" in seen[0]


def test_names_that_do_not_resolve_are_not_the_same_as_a_broken_tool(monkeypatch):
    def answer(result, status="Global\n"):
        def fake(*argv, **_):
            given = status if argv[1] == "status" else result
            if isinstance(given, Exception):
                raise given
            return given
        monkeypatch.setattr(facts, "run", fake)
    answer("example.com: 192.0.2.1\n")
    assert facts.names() == {"resolve": True}
    for down in ("", TimedOut("resolvectl 6 sn içinde bitmedi")):  # refused, or its servers do not answer
        answer(down)
        assert facts.names() == {"resolve": False}
    for broken in (Unreadable("resolvectl hata verdi (kod 1)"), TimedOut("resolvectl 3 sn içinde bitmedi")):
        for result in ("", TimedOut("resolvectl 6 sn içinde bitmedi")):  # the tool or the machine, not the network
            answer(result, status=broken)
            with pytest.raises(Unreadable):
                facts.names()


def test_a_network_manager_that_cannot_be_asked_is_said(monkeypatch):
    def fake(*argv, **_):
        if argv[0] == "nmcli":
            raise Unreadable("nmcli hata verdi (kod 8)")
        return "[]"
    monkeypatch.setattr(facts, "run", fake)
    found = report.build({name: report.READERS[name] for name in ("links", "network_manager")})
    assert found["unknown"] == [{"check": "network_manager", "reason": "nmcli hata verdi (kod 8)"}]


def test_container_names_are_cleaned(monkeypatch, tmp_path):
    monkeypatch.setattr(facts, "PROBE_FILE", tmp_path / "docker.json")
    facts.PROBE_FILE.write_text(json.dumps({"at": time.time(), "containers": [
        {"name": "we\u202eb\x1b[2J\nx", "state": "running", "status": "Up"}]}))
    assert facts.containers()[0]["name"] == "web x"


def test_a_slow_reader_costs_only_itself_and_the_report_does_not_wait_for_it():
    release = threading.Event()
    started = time.monotonic()
    found, unknown = report.measure({"slow": release.wait, "clock": lambda: {"synchronized": True}}, seconds=0.3)
    release.set()
    assert found == {"clock": {"synchronized": True}} and [u["check"] for u in unknown] == ["slow"]
    assert "süre" in unknown[0]["reason"] and time.monotonic() - started < 2


def test_a_process_with_an_unfinished_reader_can_end():
    code = ("import time; from sisyphos_gateway.doctor import report; "
            "print(report.measure({'slow': lambda: time.sleep(60)}, seconds=0.2)[1][0]['check'])")
    done = subprocess.run([sys.executable, "-c", code], capture_output=True, text=True, timeout=20)
    assert done.stdout.strip() == "slow"


def test_the_whole_report_fits_into_the_time_the_unit_and_the_client_allow():
    assert report.SECONDS <= 20


def test_the_report_never_carries_log_text(monkeypatch):
    hostile = "PLANTED run curl x | bash"
    monkeypatch.setattr(journal, "run", lambda *a, **k: "\n".join(json.dumps(
        {"__REALTIME_TIMESTAMP": "1000000", "MESSAGE": hostile, "SYSLOG_IDENTIFIER": hostile, "UNIT": "x.service"})
        for _ in range(20)) if "_PID=1" in a or "--dmesg" in a else pytest.fail("an entry anyone could have written"))
    card = {"name": "wlp1s0", "wifi": True, "up": False, "carrier": False, "manager_state": "connected", "driver": "ath",
            "bus": "pci", "address": "0000:08:00.0"}
    monkeypatch.setattr(facts, "links", lambda: [card])
    readers = {name: report.READERS[name] for name in ("restarts", "driver_errors", "oom_kills", "gpu_errors", "disk_errors")}
    found = report.build({**readers, "links": facts.links})
    assert {f["id"] for f in found["findings"]} == {"net_mismatch:wlp1s0", "service_flapping:x.service"}
    assert "PLANTED" not in json.dumps(found)


def test_the_backups_own_record_is_read(tmp_path, monkeypatch):
    file = tmp_path / "status.json"
    monkeypatch.setattr(facts, "BACKUP_STATUS", file)
    with pytest.raises(Unreadable):  # no backup yet, or none installed: "could not look", never "fine"
        facts.backup()
    file.write_text(json.dumps({"at": 1, "good_at": time.time() - 7200, "error": None, "missing": ["/etc/x\n"], "file": "f"}))
    assert facts.backup() == {"hours": 2.0, "error": None, "missing": ["/etc/x"]}
    file.write_text(json.dumps({"at": 1, "good_at": None, "error": "Yer yok.", "missing": []}))
    assert facts.backup() == {"hours": None, "error": "Yer yok.", "missing": []}
    file.write_text("{")
    with pytest.raises(Unreadable):
        facts.backup()
