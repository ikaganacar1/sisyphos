"""deploy/install-router.sh with systemctl, curl and the accounts replaced: a new machine, an upgrade, and the way back."""

import os
import re
import shlex
import subprocess
from pathlib import Path

import pytest
import yaml

from tests.test_deploy import ROOT, calls

ROUTER = ROOT / "deploy/install-router.sh"
FAKES = r'''
T="$FAKE_T"; mkdir -p "$T/new" "$T/units"
BIN="$T/llama-swap"; ETC="$T/etc"; DATA="$T/data"; UNIT="$T/units/llama-swap.service"; PROBE_SECONDS=1
sleep() { :; }
getent() { [[ -e $T/has-user ]]; }
useradd() { echo "useradd ${@: -1}" >> "$T/calls"; }
chown() { :; }
install() { local arguments=(); while (($#)); do case $1 in -o|-g) shift 2 ;; *) arguments+=("$1"); shift ;; esac; done; command install "${arguments[@]}"; }
systemctl() {
    echo "systemctl $*" >> "$T/calls"
    case $1 in is-active) [[ -e $T/active ]] ;; restart|enable) touch "$T/active" ;; esac
}
curl() { [[ -e $T/active ]] && ! grep -q broken "$BIN"; }  # the installed binary answers, unless it is the broken one
installed() { echo old > "$BIN"; echo old-unit > "$UNIT"; touch "$T/active"; }
echo new > "$T/new/llama-swap"; echo new-unit > "$T/new/llama-swap.service"
SWEEP="$T/llama-swap-sweep"; for name in sweep.py llama-swap-sweep.service llama-swap-sweep.timer; do echo "$name" > "$T/new/$name"; done
'''


def router(tmp_path: Path, body: str, stdin: str = ""):
    program = f"source {shlex.quote(str(ROUTER))}; {FAKES}\n{body}"
    result = subprocess.run(["bash", "-c", program], capture_output=True, text=True, input=stdin, cwd="/", timeout=60,
                            env={**os.environ, "FAKE_T": str(tmp_path / "t")})
    return result, tmp_path / "t"


def test_a_machine_that_has_nothing_yet(tmp_path):
    result, root = router(tmp_path, 'prepare ika; switch_router "$T/new"')
    assert result.returncode == 0, result.stderr
    assert (root / "llama-swap").read_text() == "new\n" and (root / "units/llama-swap.service").read_text() == "new-unit\n"
    assert "useradd llama-swap-admin" in calls(root) and "systemctl enable llama-swap" in calls(root)
    config = yaml.safe_load((root / "etc/config.yaml").read_text())
    assert config["models"] == {} and "*" not in str(config["security"])
    assert (root / "etc/config.yaml").stat().st_mode & 0o777 == 0o640 and (root / "etc/backups").is_dir()


def test_the_owners_configuration_is_never_touched(tmp_path):
    result, root = router(tmp_path, 'mkdir "$ETC"; echo mine > "$ETC/config.yaml"; touch "$T/has-user"; prepare ika')
    assert result.returncode == 0, result.stderr
    assert (root / "etc/config.yaml").read_text() == "mine\n" and calls(root) == []


def test_the_same_router_again_neither_asks_nor_restarts(tmp_path):
    result, root = router(tmp_path, 'installed; cp "$BIN" "$UNIT" "$T/new/"; switch_router "$T/new"')
    assert result.returncode == 0, result.stderr
    assert not any("restart" in call for call in calls(root))


@pytest.mark.parametrize("answer", ["", "no\n", "y\n"])
def test_a_running_router_is_only_replaced_after_a_yes(tmp_path, answer):
    result, root = router(tmp_path, 'installed; switch_router "$T/new"', stdin=answer)
    assert result.returncode != 0 and "nothing changed" in result.stderr
    assert (root / "llama-swap").read_text() == "old\n" and not any("restart" in call for call in calls(root))


def test_an_upgrade(tmp_path):
    result, root = router(tmp_path, 'installed; switch_router "$T/new"', stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert (root / "llama-swap").read_text() == "new\n" and "systemctl restart llama-swap" in calls(root)


def test_a_router_that_does_not_answer_gives_way_to_the_one_before(tmp_path):
    result, root = router(tmp_path, 'installed; echo broken > "$T/new/llama-swap"; switch_router "$T/new"', stdin="yes\n")
    assert result.returncode != 0 and result.stderr.rstrip().endswith("the router before is back")
    assert (root / "llama-swap").read_text() == "old\n" and (root / "units/llama-swap.service").read_text() == "old-unit\n"


def test_a_download_with_another_hash_is_refused(tmp_path):
    body = 'curl() { while (($#)); do [[ $1 == -o ]] && echo other > "$2"; shift; done; }; fetch_binary "$T/fetched"'
    result, root = router(tmp_path, body)
    assert result.returncode != 0 and "not the pinned release" in result.stderr and not (root / "fetched").exists()


def test_the_sweep_comes_with_the_router_and_is_tried_right_away(tmp_path):
    result, root = router(tmp_path, 'installed; put_sweep "$T/new"')
    assert result.returncode == 0, result.stderr
    assert (root / "llama-swap-sweep").read_text() == "sweep.py\n" and os.access(root / "llama-swap-sweep", os.X_OK)
    assert (root / "units/llama-swap-sweep.timer").exists() and (root / "units/llama-swap-sweep.service").exists()
    assert calls(root) == ["systemctl daemon-reload", "systemctl enable --now llama-swap-sweep.timer",
                           "systemctl start llama-swap-sweep.service"]


def test_a_sweep_that_does_not_run_is_said(tmp_path):
    result, _ = router(tmp_path, 'systemctl() { [[ $1 != start ]]; }; put_sweep "$T/new"')
    assert result.returncode != 0 and "journalctl -u llama-swap-sweep" in result.stderr


def test_the_script_has_the_standard_shape():
    script = ROUTER.read_text()
    assert os.access(ROUTER, os.X_OK) and "set -euo pipefail" in script and "flock -n 9" in script
    assert script.rstrip().splitlines()[-1] == 'if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi'
    assert re.search(r"(?m)^ARCHIVE_SHA256=[0-9a-f]{64}$", script) and "releases/latest" not in script
    assert 'cmp -s - "$SCRIPT"' in script and script.count("as_owner git") == 4
    result = subprocess.run(["bash", str(ROUTER)], capture_output=True, text=True, cwd="/")
    assert result.returncode != 0 and "sudo" in result.stderr


def test_every_script_the_readme_names_is_there():
    named = set(re.findall(r"deploy/[\w-]+\.sh", (ROOT / "README.md").read_text()))
    assert "deploy/install-router.sh" in named and all((ROOT / name).is_file() for name in named)
