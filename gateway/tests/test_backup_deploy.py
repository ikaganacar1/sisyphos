"""The nightly backup's units, and how the installer lets them follow the release."""

import os
import re
import subprocess

from tests.test_deploy import ROOT, SHA_NEW, SHA_OLD, calls, gateway, unit

UNITS = ("sisyphos-backup.service", "sisyphos-backup.timer")
BACKUP = r'''
with_backup() {  # the new release carries the backup, the old one does not
    local units="$PREFIX/releases/$SHA_NEW/backup-units" name
    mkdir -p "$units" "$PREFIX/releases/$SHA_NEW/bin" "$T/disk"
    for name in "${BACKUP_UNITS[@]}"; do echo "$name" > "$units/$name"; done
    printf '#!/bin/bash\necho "sisyphos-backup $*" >> "%s/calls"\n[[ ! -e %s/no-disk ]]\n' "$T" "$T" > "$PREFIX/releases/$SHA_NEW/bin/sisyphos-backup"
    chmod +x "$PREFIX/releases/$SHA_NEW/bin/sisyphos-backup"
}
install() { local arguments=(); while (($#)); do case $1 in -o|-g) shift 2 ;; *) arguments+=("$1"); shift ;; esac; done; command install "${arguments[@]}"; }
setup; echo active > "$T/gw-state"; echo active > "$T/edge-state"
'''


def test_the_service_reads_what_it_names_and_writes_only_its_own_two_folders():
    service = unit("sisyphos-backup.service")
    assert service["ProtectSystem"] == ["strict"] and service["CapabilityBoundingSet"] == ["CAP_DAC_READ_SEARCH"]
    assert service["ReadWritePaths"] == ["-/mnt/2tb_ssd/sisyphos-backup"] and service["StateDirectory"] == ["sisyphos-backup"]
    assert service["ProtectHome"] == ["tmpfs"] and service["BindReadOnlyPaths"] == ["-@OWNER_HOME@/.config/sisyphos-android"]
    assert service["PrivateNetwork"] == ["yes"] and service["NoNewPrivileges"] == ["yes"] and service["UMask"] == ["0077"]
    timer = (ROOT / "deploy/systemd/sisyphos-backup.timer").read_text()
    assert "OnCalendar=*-*-* 04:30" in timer and "Persistent=true" in timer


def test_the_folder_is_the_same_in_the_command_the_unit_and_the_installer():
    from sisyphos_gateway import backup
    script = (ROOT / "deploy/install-gateway.sh").read_text()
    assert re.search(r"^BACKUP_DIR=(\S+)", script, re.M)[1] == "/mnt/2tb_ssd/sisyphos-backup" == str(backup.TARGET)
    assert re.search(r"BACKUP_UNITS=\((.*)\)", script)[1].split() == list(UNITS)


def test_the_real_systemd_accepts_the_units(tmp_path):
    for name in UNITS:
        text = (ROOT / "deploy/systemd" / name).read_text().replace("@OWNER_HOME@", "/home/x")
        (tmp_path / name).write_text(re.sub(r"(?m)^ExecStart=\S+", "ExecStart=/usr/bin/true", text))
    result = subprocess.run(["systemd-analyze", "verify", *(str(tmp_path / n) for n in UNITS)], capture_output=True, text=True, timeout=60)
    assert "backup" not in result.stderr, result.stderr


def test_an_install_switches_it_on_and_takes_the_first_backup_before_the_doctor_looks(tmp_path):
    result, root = gateway(tmp_path, BACKUP + 'with_backup; switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    done = calls(root)
    assert "systemctl enable --now sisyphos-backup.timer" in done and "sisyphos-backup now" in done
    assert (root / "disk/backup").stat().st_mode & 0o777 == 0o700
    assert all((root / "units" / name).exists() for name in UNITS)
    script = (ROOT / "deploy/install-gateway.sh").read_text()
    assert len(re.findall(r"backup_follows \|\| backup_ok=false.*\n\s+doctor_follows", script)) == 2


def test_a_backup_that_fails_is_reported_and_the_gateway_stays(tmp_path):
    result, root = gateway(tmp_path, BACKUP + 'with_backup; touch "$T/no-disk"; switch_release "$SHA_NEW"')
    assert result.returncode != 0 and "the nightly backup needs attention" in result.stderr
    assert os.readlink(root / "opt/current") == f"releases/{SHA_NEW}" and (root / "opt/releases" / SHA_NEW / ".good").exists()


def test_without_the_disk_no_folder_is_made_on_the_system_disk(tmp_path):
    result, root = gateway(tmp_path, BACKUP + 'with_backup; rmdir "$T/disk"; touch "$T/no-disk"; switch_release "$SHA_NEW"')
    assert result.returncode != 0 and not (root / "disk").exists()


def test_a_rollback_to_a_release_without_it_switches_it_off_and_keeps_the_backups(tmp_path):
    body = BACKUP + 'with_backup; switch_release "$SHA_NEW" > /dev/null; touch "$BACKUP_DIR/old.tar.gz"; rollback_release'
    result, root = gateway(tmp_path, body, stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert os.readlink(root / "opt/current") == f"releases/{SHA_OLD}"
    assert "systemctl disable --now sisyphos-backup.timer" in calls(root) and (root / "disk/backup/old.tar.gz").exists()
    assert not any((root / "units" / name).exists() for name in UNITS) and not (root / "backup-link").is_symlink()
