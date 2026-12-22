"""The doctor's units, its part of the installer (driven with fakes) and the sandbox check."""

import json
import os
import re
import shutil
import subprocess
from pathlib import Path

import pytest

from sisyphos_gateway.doctor import client, facts, probe
from tests.test_deploy import ROOT, SHA_NEW, SHA_OLD, calls, gateway, unit

UNITS = ("sisyphos-doctor.socket", "sisyphos-doctor@.service", "sisyphos-doctor-probe.service", "sisyphos-doctor-probe.timer")


def test_the_doctor_runs_unprivileged_and_can_only_read():
    doctor = unit("sisyphos-doctor@.service")
    assert doctor["User"] == ["sisyphos-doctor"] and doctor["SupplementaryGroups"] == ["systemd-journal"]
    for name in ("NoNewPrivileges", "PrivateTmp", "PrivateDevices", "ProtectHome", "ProtectKernelTunables",
                 "ProtectKernelModules", "ProtectKernelLogs", "ProtectControlGroups", "ProtectClock", "ProtectHostname",
                 "RestrictSUIDSGID", "RestrictNamespaces", "RestrictRealtime", "LockPersonality"):
        assert doctor[name] == ["yes"], name
    assert doctor["ProtectSystem"] == ["strict"] and doctor["CapabilityBoundingSet"] == [""]
    assert doctor["IPAddressDeny"] == ["any"] and doctor["IPAddressAllow"] == ["localhost"]
    assert not {"ReadWritePaths", "AmbientCapabilities", "StateDirectory", "Environment"} & set(doctor)
    assert "docker" not in doctor["SupplementaryGroups"][0]
    assert set(doctor["InaccessiblePaths"][0].split()) == {"-/run/docker.sock", "-/run/sisyphos-gateway", "-/etc/sisyphos",
                                                           "-/var/lib/sisyphos-gateway"}
    assert doctor["SystemCallFilter"] == ["@system-service"] and doctor["SystemCallArchitectures"] == ["native"]
    assert doctor["MemoryMax"] == ["512M"] and doctor["TasksMax"] == ["64"]
    assert float(doctor["RuntimeMaxSec"][0]) < client.TIMEOUT


def test_the_socket_is_for_the_owner_and_the_group_and_survives_a_burst():
    socket = unit("sisyphos-doctor.socket")
    assert socket["ListenStream"] == [client.SOCKET] and socket["SocketMode"] == ["0660"]
    assert socket["SocketUser"] == ["@OWNER@"] and socket["SocketGroup"] == ["sisyphos-doctor"]
    assert socket["Accept"] == ["yes"] and socket["TriggerLimitIntervalSec"] == ["0"]


def test_the_root_part_takes_no_input_and_writes_where_the_doctor_reads():
    root = unit("sisyphos-doctor-probe.service")
    assert root["ExecStart"] == ["/opt/sisyphos-gateway/current/bin/python -I -m sisyphos_gateway.doctor.probe"]
    assert probe.TARGET == facts.PROBE_FILE == Path("/run") / root["RuntimeDirectory"][0] / "docker.json"
    assert root["PrivateNetwork"] == ["yes"] and root["CapabilityBoundingSet"] == [""] and "User" not in root
    assert root["LogLevelMax"] == ["warning"] and root["SyslogLevel"] == ["err"]  # quiet, but its errors are kept
    timer = unit("sisyphos-doctor-probe.timer")
    assert timer["OnUnitActiveSec"] == ["5min"] and timer["OnBootSec"] == ["1min"]


def test_no_unit_starts_when_the_current_release_has_no_doctor():
    """Covers what the installer cannot: a dropped terminal half way, or an older commit's own installer."""
    for name in UNITS:
        assert "/opt/sisyphos-gateway/current/doctor-units" in unit(name)["ConditionPathExists"], name


@pytest.mark.skipif(shutil.which("systemd-analyze") is None, reason="systemd-analyze is not installed")
def test_the_real_systemd_accepts_the_units(tmp_path):
    for name in UNITS:
        text = (ROOT / "deploy" / "systemd" / name).read_text()
        text = text.replace("/opt/sisyphos-gateway/current/bin/python", "/usr/bin/python3")
        (tmp_path / name).write_text(re.sub(r"(?m)^(User|Group|SocketUser|SocketGroup)=.*", r"\1=root", text))
    shutil.copy(tmp_path / "sisyphos-doctor@.service", tmp_path / "sisyphos-doctor@1.service")
    result = subprocess.run(["systemd-analyze", "verify", *(str(tmp_path / n) for n in (*UNITS, "sisyphos-doctor@1.service")
                             if n != "sisyphos-doctor@.service")], capture_output=True, text=True, timeout=60)
    assert "doctor" not in result.stderr, result.stderr


DOCTOR = r'''
DOCTOR_LINK="$T/doctor-link"
runuser() { echo "runuser $*" >> "$T/calls"; [[ ! -e $T/doctor-dead ]] || return 1; printf '%s' "${ANSWER:-{\"unknown\": []\}}"; }
with_doctor() {  # the new release carries the doctor, the old one does not
    local units="$PREFIX/releases/$SHA_NEW/doctor-units" name
    mkdir -p "$units"
    for name in "${DOCTOR_UNITS[@]}"; do echo "$name" > "$units/$name"; done
    echo "SocketUser=kagan" >> "$units/sisyphos-doctor.socket"
}
setup; echo active > "$T/gw-state"; echo active > "$T/edge-state"
'''


def test_an_install_starts_the_doctor_of_the_new_release_and_asks_it_as_the_owner(tmp_path):
    result, root = gateway(tmp_path, DOCTOR + 'with_doctor; switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert all((root / "units" / name).exists() for name in UNITS)
    assert os.readlink(root / "doctor-link").endswith("/current/bin/sisyphos-doctor")
    done = calls(root)
    assert done.index("systemctl restart sisyphos-gateway") < done.index("systemctl restart sisyphos-doctor.socket")
    assert any(c.startswith("runuser -u kagan -- ") and c.endswith("sisyphos-doctor --json") for c in done)
    assert "the doctor answers" in result.stdout


def test_what_the_doctor_cannot_read_is_listed_but_does_not_fail_the_install(tmp_path):
    answer = json.dumps({"unknown": [{"check": "gpus", "reason": "panel cevap vermiyor"}]})
    result, _ = gateway(tmp_path, DOCTOR + 'with_doctor; switch_release "$SHA_NEW"', ANSWER=answer)
    assert result.returncode == 0 and "gpus: panel cevap vermiyor" in result.stderr


def test_a_dead_doctor_is_reported_and_the_gateway_stays(tmp_path):
    result, root = gateway(tmp_path, DOCTOR + 'with_doctor; touch "$T/doctor-dead"; switch_release "$SHA_NEW"')
    assert result.returncode != 0 and "the gateway is not affected" in result.stderr
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"
    assert (root / "opt" / "releases" / SHA_NEW / ".good").exists() and "the gateway answers" in result.stdout


def test_a_rollback_to_a_release_without_a_doctor_switches_it_off(tmp_path):
    body = DOCTOR + 'with_doctor; switch_release "$SHA_NEW" > /dev/null; rollback_release'
    result, root = gateway(tmp_path, body, stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_OLD}"
    assert "systemctl disable --now sisyphos-doctor.socket sisyphos-doctor-probe.timer" in calls(root)
    assert not any((root / "units" / name).exists() for name in UNITS) and not (root / "doctor-link").is_symlink()
    done = calls(root)
    assert "systemctl daemon-reload" in done[done.index("systemctl disable --now sisyphos-doctor.socket sisyphos-doctor-probe.timer"):]


def test_the_doctor_follows_even_when_the_gateway_does_not_answer(tmp_path):
    result, root = gateway(tmp_path / "up", DOCTOR + 'with_doctor; touch "$T/gw-dead"; switch_release "$SHA_NEW"')
    assert result.returncode != 0 and (root / "units" / "sisyphos-doctor.socket").exists()  # now it is needed most
    assert "journalctl -u sisyphos-gateway" in result.stderr
    body = DOCTOR + 'with_doctor; switch_release "$SHA_NEW" > /dev/null; touch "$T/gw-dead"; rollback_release'
    result, root = gateway(tmp_path / "back", body, stdin="yes\n")
    assert result.returncode != 0 and not any((root / "units" / name).exists() for name in UNITS)


def test_a_release_without_a_doctor_on_a_server_without_one_does_nothing_about_it(tmp_path):
    result, root = gateway(tmp_path, DOCTOR + 'switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert not [c for c in calls(root) if "doctor" in c]


def test_the_release_carries_its_own_units_and_the_owner_name_is_checked():
    script = (ROOT / "deploy" / "install-gateway.sh").read_text()
    main = script[script.index("main() {"):]
    assert main.index('$target/doctor-units/$name') < main.index('touch "$target/.complete"')
    assert '[[ $OWNER =~ ^[a-z_][a-z0-9_-]*$ ]]' in main
    assert re.search(r"DOCTOR_UNITS=\((.*)\)", script).group(1).split() == list(UNITS)


def test_the_sandbox_check_uses_the_installed_units_own_settings():
    script = ROOT / "deploy" / "check-doctor.sh"
    out = subprocess.run(["bash", "-c", f'source "{script}"; sandbox_settings "{ROOT}/deploy/systemd/sisyphos-doctor@.service"'],
                         capture_output=True, text=True, check=True).stdout.splitlines()
    assert "User=sisyphos-doctor" in out and "ProtectSystem=strict" in out and "IPAddressDeny=any" in out
    assert not [line for line in out if line.startswith(("ExecStart", "Standard", "Type", "RuntimeMaxSec"))]
    refused = subprocess.run(["bash", str(script)], capture_output=True, text=True)
    assert os.geteuid() == 0 or (refused.returncode == 1 and "sudo" in refused.stderr)
