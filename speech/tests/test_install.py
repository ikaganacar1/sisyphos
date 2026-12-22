"""deploy/install-speech.sh with systemctl, curl and the release's python replaced; and the two units."""

import hashlib
import os
import re
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "deploy/install-speech.sh"
OLD, NEW = "releases/" + "a" * 40, "releases/" + "b" * 40
SETUP = r'''
source "$SCRIPT"
PREFIX="$T/opt"; UNIT_DIR="$T/units"; mkdir -p "$UNIT_DIR"
systemctl() { echo "systemctl $*" >> "$T/calls"; }
curl() { local out="" last=""; while (($#)); do case $1 in -o) out="$2"; shift ;; *) last="$1" ;; esac; shift; done
         echo "curl $last" >> "$T/calls"; cp "$T/web/${last##*/}" "$out"; }
release() {  # $1 = releases/<sha>, $2 = the check's result, $3 = its files
    mkdir -p "$PREFIX/$1/bin" "$PREFIX/$1/units" "$PREFIX/files/$3"
    printf '#!/bin/bash\necho "check %s" >> "%s/calls"\nexit %s\n' "$1" "$T" "$2" > "$PREFIX/$1/bin/python"; chmod +x "$PREFIX/$1/bin/python"
    for name in "${UNITS[@]}"; do echo "$1" > "$PREFIX/$1/units/$name"; done
    ln -s "$PREFIX/files/$3" "$PREFIX/$1/files"
}
'''


def run(tmp_path, body):
    result = subprocess.run(["bash", "-c", SETUP + body], capture_output=True, text=True, timeout=30,
                            env={"PATH": os.environ["PATH"], "T": str(tmp_path), "SCRIPT": str(SCRIPT)})
    calls = tmp_path / "calls"
    return result, calls.read_text().splitlines() if calls.exists() else []


def lock(tmp_path, *files, digest=None):
    (tmp_path / "web").mkdir(exist_ok=True)
    lines = ["# a comment", ""]
    for name, text in files:
        (tmp_path / "web" / Path(name).name).write_text(text)
        lines.append(f"{digest or hashlib.sha256(text.encode()).hexdigest()}  {name}  https://example.org/{Path(name).name}")
    (tmp_path / "files.lock").write_text("\n".join(lines) + "\n")


def test_downloads_each_file_once_and_replaces_a_damaged_one(tmp_path):
    lock(tmp_path, ("m/one.bin", "bir"), ("two.bin", "iki"))
    fetch = 'fetch_files "$T/files.lock" "$T/files"; '
    result, calls = run(tmp_path, fetch + fetch + 'echo bozuk > "$T/files/two.bin"; ' + fetch)
    assert result.returncode == 0, result.stderr
    assert (tmp_path / "files/m/one.bin").read_text() == "bir" and (tmp_path / "files/two.bin").read_text() == "iki"
    assert calls == ["curl https://example.org/one.bin", "curl https://example.org/two.bin", "curl https://example.org/two.bin"]


def test_a_file_with_another_content_is_refused_and_not_kept(tmp_path):
    lock(tmp_path, ("one.bin", "bir"), digest="0" * 64)
    result, _ = run(tmp_path, 'fetch_files "$T/files.lock" "$T/files"')
    assert result.returncode != 0 and "not the pinned file" in result.stderr
    assert list((tmp_path / "files").iterdir()) == []


@pytest.mark.parametrize("line", ["{0}  ../x  https://example.org/x", "{0}  /etc/x  https://example.org/x",
                                  "{0}  x  http://example.org/x", "abc  x  https://example.org/x"])
def test_a_line_that_leads_elsewhere_is_refused(tmp_path, line):
    (tmp_path / "files.lock").write_text(line.format("0" * 64) + "\n")
    result, calls = run(tmp_path, 'fetch_files "$T/files.lock" "$T/files"')
    assert result.returncode != 0 and calls == []


def test_a_release_that_works_stays_and_only_the_one_before_is_kept(tmp_path):
    result, calls = run(tmp_path, f'release releases/older 0 f0; release {OLD} 0 f1; release {NEW} 0 f2; '
                                  f'ln -s {OLD} "$PREFIX/current"; switch_release {NEW}')
    assert result.returncode == 0, result.stderr
    assert os.readlink(tmp_path / "opt/current") == NEW
    assert (tmp_path / "units/sisyphos-speech.service").read_text().strip() == NEW
    assert calls.index("systemctl stop sisyphos-speech.service") < calls.index("systemctl restart sisyphos-speech.socket") < calls.index(f"check {NEW}")
    assert sorted(p.name for p in (tmp_path / "opt/files").iterdir()) == ["f1", "f2"]
    assert sorted("releases/" + p.name for p in (tmp_path / "opt/releases").iterdir()) == [OLD, NEW]


def test_installing_the_same_release_again_keeps_its_files(tmp_path):
    result, _ = run(tmp_path, f'release {NEW} 0 f2; ln -s {NEW} "$PREFIX/current"; switch_release {NEW}')
    assert result.returncode == 0, result.stderr
    assert (tmp_path / "opt/files/f2").is_dir() and (tmp_path / "opt" / NEW).is_dir()


def test_a_release_that_cannot_speak_gives_way_to_the_one_before(tmp_path):
    result, calls = run(tmp_path, f'release {OLD} 0 f1; release {NEW} 1 f2; ln -s {OLD} "$PREFIX/current"; switch_release {NEW}')
    assert result.returncode != 0 and "is back" in result.stderr
    assert os.readlink(tmp_path / "opt/current") == OLD
    assert (tmp_path / "units/sisyphos-speech.socket").read_text().strip() == OLD
    assert not any("disable" in call for call in calls)


def test_a_first_release_that_cannot_speak_is_switched_off(tmp_path):
    result, calls = run(tmp_path, f'release {NEW} 1 f2; switch_release {NEW}')
    assert result.returncode != 0 and "switched off" in result.stderr
    assert calls[-1] == "systemctl disable --now sisyphos-speech.socket"


def test_root_runs_nothing_from_the_checkout_and_packages_are_pinned():
    script = SCRIPT.read_text()
    assert not re.findall(r"^\s*git ", script, re.M) and script.count("as_owner git") == 3
    assert "--require-hashes" in script and "--only-binary=:all:" in script
    assert all(" -I " in line for line in script.splitlines() if "bin/python" in line and "exec" not in line and "#" not in line)
    lines = (ROOT / "speech/requirements.lock").read_text().splitlines()
    pins = [line for line in lines if not line.startswith("--")]
    assert len(pins) > 20 and all("==" in line and "--hash=sha256:" in line for line in pins)
    wanted = [line for line in (ROOT / "speech/requirements.in").read_text().splitlines() if line and not line.startswith("#")]
    assert all(any(pin.startswith(line + " ") for pin in pins) for line in wanted)


def test_the_service_has_no_network_and_nothing_to_write_to():
    service = (ROOT / "deploy/systemd/sisyphos-speech.service").read_text().splitlines()
    for line in ("User=sisyphos-speech", "PrivateNetwork=yes", "RestrictAddressFamilies=AF_UNIX", "ProtectSystem=strict",
                 "ProtectHome=yes", "NoNewPrivileges=yes", "CapabilityBoundingSet=", "MemoryMax=3G"):
        assert line in service, line
    assert not any(line.startswith(("ReadWritePaths", "StateDirectory", "SupplementaryGroups")) for line in service)
    listening = (ROOT / "deploy/systemd/sisyphos-speech.socket").read_text().splitlines()
    assert "SocketUser=sisyphos" in listening and "SocketMode=0600" in listening


def test_the_real_systemd_accepts_the_units(tmp_path):
    for name in ("sisyphos-speech.socket", "sisyphos-speech.service"):
        text = (ROOT / "deploy/systemd" / name).read_text()
        (tmp_path / name).write_text(re.sub(r"(?m)^ExecStart=\S+", "ExecStart=/usr/bin/true", text))
    result = subprocess.run(["systemd-analyze", "verify", *map(str, tmp_path.iterdir())], capture_output=True, text=True, timeout=60)
    assert "speech" not in result.stderr, result.stderr
