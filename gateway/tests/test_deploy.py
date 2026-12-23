import os
import pty
import re
import shlex
import sqlite3
import shutil
import subprocess
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "deploy" / "install-gateway.sh"
SEARXNG = ROOT / "deploy" / "install-searxng.sh"


def unit(name: str) -> dict[str, list[str]]:
    values: dict[str, list[str]] = {}
    for line in (ROOT / "deploy" / "systemd" / name).read_text().splitlines():
        if "=" in line and not line.startswith(("#", "[")):
            key, value = line.split("=", 1)
            values.setdefault(key.strip(), []).append(value.strip())
    return values


def test_the_gateway_runs_unprivileged_on_its_socket_from_the_current_release():
    gateway = unit("sisyphos-gateway.service")
    assert gateway["User"] == ["sisyphos"] and gateway["Group"] == ["sisyphos"]
    assert gateway["ExecStart"] == ["/opt/sisyphos-gateway/current/bin/sisyphos-gateway"]
    assert "SISYPHOS_UDS=/run/sisyphos-gateway/gateway.sock" in gateway["Environment"]
    assert "SISYPHOS_CAPABILITIES=/etc/sisyphos/capabilities.yaml" in gateway["Environment"]
    assert gateway["RuntimeDirectoryMode"] == ["0750"] and gateway["StateDirectoryMode"] == ["0700"]
    assert gateway["NoNewPrivileges"] == ["yes"] and gateway["ProtectSystem"] == ["strict"]
    assert gateway["CapabilityBoundingSet"] == [""]
    assert "SISYPHOS_SEARXNG=http://127.0.0.1:8890" in gateway["Environment"]


def test_the_gateway_may_open_the_doctors_socket_and_its_group_is_made_first():
    assert unit("sisyphos-gateway.service")["SupplementaryGroups"] == ["sisyphos-doctor"]
    script = SCRIPT.read_text()
    assert script.index("--shell /usr/sbin/nologin sisyphos-doctor") < script.index('step "Switch to release')


def test_the_edge_unit_and_the_install_script_agree():
    script = SCRIPT.read_text()
    edge = unit("sisyphos-edge.service")
    assert all("/etc/sisyphos/edge/nginx.conf" in line for line in edge["ExecStart"] + edge["ExecStartPre"])
    assert edge["PIDFile"] == ["/run/sisyphos-edge/edge.pid"] and "RUN_DIR=/run/sisyphos-edge" in script
    assert "user www-data sisyphos;" in script  # workers join the gateway's group to open its socket (D2)
    assert "GATEWAY_SOCKET=/run/sisyphos-gateway/gateway.sock" in script


def test_the_install_script_refuses_without_root():
    result = subprocess.run(["bash", str(SCRIPT)], capture_output=True, text=True, cwd="/")
    assert result.returncode != 0 and "sudo" in result.stderr


def test_root_never_runs_git_in_the_checkout():
    script = SCRIPT.read_text()
    assert "safe.directory" not in script
    assert not re.search(r"(?m)^\s*(?!as_owner)\S.*\bgit -C\b", script.replace("as_owner() {", ""))
    assert "runuser -u \"$OWNER\"" in script and "env -i" in script
    assert 'as_owner cat "$REPO/deploy/host.env"' in script
    assert not re.search(r"(?m)^\s*(source|\.)\s", script)  # host.env is never executed


def test_the_install_script_checks_itself_and_its_arguments_and_locks():
    script = SCRIPT.read_text()
    assert 'cmp -s - "$SCRIPT"' in script
    assert "^[0-9a-f]{40}$" in script
    assert "flock -n 9" in script
    lock = re.search(r"(?m)^LOCK=(\S+)", script).group(1)
    assert lock.startswith("/run/") and not lock.startswith("/run/lock")
    assert script.rstrip().splitlines()[-1] == 'if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi'


def test_every_python_call_is_isolated_and_pip_uses_hashes():
    script = SCRIPT.read_text()
    calls = [line for line in script.splitlines()
             if not line.lstrip().startswith("#") and re.search(r"(/usr/bin/python3|bin/python)\s", line)]
    assert calls
    for line in calls:
        assert re.search(r"python3?\s+-I\b", line), line
    assert "--only-binary=:all:" in script and "--require-hashes" in script
    package = re.search(r"(?m)^.*pip install[^\n]*(?:\\\n[^\n]*)*\"\$SRC/gateway\"", script).group(0)
    package = package[package.rindex("pip install"):]
    assert "--no-index" in package and "--no-deps" in package and "--no-build-isolation" in package


def test_nothing_is_replaced_before_the_new_config_is_tested():
    script = SCRIPT.read_text()
    main = script[script.index("main() {"):]
    switch = main.index('step "Switch')
    assert main.index("nginx -t") < switch
    assert main.index("sisyphos_gateway.pair init") < switch
    assert main.index("nginx.conf.new") < main.index("nginx -t")
    assert 'mv -T "$PREFIX/current.new"' not in main  # only switch_release, called after the checks, does it


def test_the_export_is_checked_and_secrets_are_written_private():
    script = SCRIPT.read_text()
    assert 'find "$SRC" ! -type f ! -type d' in script and "contains links or special files" in script
    assert script.index('find "$SRC" ! -type f ! -type d') > script.index("tar -x")
    assert re.search(r"\(umask 077;[^\n]*host\.env\.new", script)


def test_the_rollback_bundle_is_replaced_only_when_switching_releases():
    script = SCRIPT.read_text()
    guard = 'if [[ -n $previous && $previous != "releases/$sha" ]]; then switching=true; fi'
    assert script.count(guard) == 1
    switch = script[script.index("switch_release() {"):script.index("rollback_release() {")]
    assert 'if [[ $switching == true ]]; then' in switch and "save_bundle" in switch
    bundle = script[script.index("save_bundle() {"):script.index("put() {")]
    assert "rollback.new" in bundle and 'mv -T "$PREFIX/rollback.new" "$PREFIX/rollback"' in bundle
    assert ".prev" not in script and "previous symlink" not in script
    assert not re.search(r"ln -s\S* [^\n]*\bprevious\b", script)


def test_the_logrotate_file_is_installed():
    assert "/etc/logrotate.d/sisyphos-edge" in SCRIPT.read_text()
    assert (ROOT / "deploy" / "logrotate" / "sisyphos-edge").is_file()


def test_the_install_script_never_does_the_cutover():
    # The doctor and the nightly backup are local and change nothing that runs, so the script may start them; the
    # gateway, the edge and the firewall never.
    script = "\n".join(line for line in SCRIPT.read_text().splitlines()
                       if "sisyphos-doctor" not in line and "sisyphos-backup.timer" not in line)
    for forbidden in ("ufw ", "docker ", "systemctl enable", "systemctl start"):
        assert forbidden not in script


def test_the_scripts_are_valid_bash_and_executable():
    for path in (SCRIPT, SEARXNG, ROOT / "deploy" / "make-lock.sh", ROOT / "deploy" / "install-panel.sh"):
        subprocess.run(["bash", "-n", str(path)], check=True)
        assert os.access(path, os.X_OK)


def test_the_host_env_example_uses_a_documentation_address():
    text = (ROOT / "deploy" / "host.env.example").read_text()
    assert "PUBLIC_IP=203.0.113.10" in text and "LAN_IP=10.10.10.10" in text


def test_the_lock_is_hash_pinned_and_holds_only_runtime_packages():
    lines = [line for line in (ROOT / "gateway" / "requirements.lock").read_text().splitlines() if line.strip()]
    assert lines
    for line in lines:
        assert re.fullmatch(r"[A-Za-z0-9_.-]+==\S+( --hash=sha256:[0-9a-f]{64})+", line), line[:60]
    lock = "\n".join(lines).replace("_", "-")
    for name in ("fastapi", "uvicorn", "httpx", "cryptography", "segno", "pillow", "pypdf", "pyyaml",
                 "python-multipart", "websockets", "setuptools", "trafilatura"):
        assert re.search(rf"(?im)^{re.escape(name)}==", lock), name
    assert not re.search(r"(?im)^(pytest|pip|packaging|sisyphos-gateway)==", lock)


def test_the_searxng_script_pins_the_image_and_locks_the_container_down():
    script = SEARXNG.read_text()
    assert re.search(r"(?m)^IMAGE=\S+@sha256:[0-9a-f]{64}$", script)
    assert re.search(r"(?m)^PORT=127\.0\.0\.1:\d+$", script) and '-p "$PORT:8080"' in script
    assert not re.search(r"-p\s+\"?\d", script) and "0.0.0.0" not in script
    for needed in ("no-new-privileges", "--cap-drop ALL", '--user "$SEARXNG_ID:$SEARXNG_ID"',
                   "SEARXNG_ID=977", "FORCE_OWNERSHIP=false", '-v "$DIR:/etc/searxng:ro"'):
        assert needed in script, needed


def test_the_searxng_settings_are_private_and_json_enabled():
    script = SEARXNG.read_text()
    assert "keep_only: [duckduckgo, yahoo, yandex]" in script
    assert "- name: yahoo\n    disabled: false" in script and "- name: yandex\n    disabled: false" in script
    assert "bing" not in script
    assert "limiter: false" in script and "formats: [html, json]" in script
    write = script[script.index("write_settings()"):script.index("check_answer()")]
    assert "umask 077" in write and write.index("umask 077") < write.index("settings.yml.stage")
    assert 'chown "root:$SEARXNG_ID"' in write and "chmod 0640" in write
    assert "mv -f" not in write  # the staged file replaces the live one only in the cutover, after the pull
    assert "install -d -o root -g \"$SEARXNG_ID\" -m 0750" in script
    assert "openssl rand -hex 32" in script and "[0-9a-f]{64}" in script  # an existing secret is kept


def test_the_searxng_script_has_the_standard_shape():
    script = SEARXNG.read_text()
    assert script.startswith("#!/usr/bin/env bash\n")
    assert "set -euo pipefail" in script and "umask 022" in script and "\ncd /\n" in script
    assert script.rstrip().splitlines()[-1] == 'if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi'
    assert "sisyphos.want" in script and "docker rm -f" in script
    result = subprocess.run(["bash", str(SEARXNG)], capture_output=True, text=True, cwd="/")
    assert result.returncode != 0 and "sudo" in result.stderr


def test_searxng_keeps_the_old_service_until_the_new_one_is_healthy():
    script = SEARXNG.read_text()
    backup = script.index('cp -p "$DIR/settings.yml" "$DIR/settings.yml.prev"')
    assert script.index('write_settings "$secret"') < script.index("docker pull") < backup
    assert backup < script.index('mv -f "$DIR/settings.yml.stage" "$DIR/settings.yml"')
    assert 'docker rename "$NAME" "$NAME-prev"' in script and 'docker stop "$NAME-prev"' in script
    assert script.index('docker rename "$NAME" "$NAME-prev"') < script.index('docker run -d --name "$NAME"')
    main = script[script.index("main() {"):]
    assert main.index("wait_healthy") < main.rindex('docker rm -f "$NAME-prev"')
    assert main.index("wait_healthy") < main.index('rm -f "$DIR/settings.yml.prev"')
    rollback = script[script.index("rollback() {"):script.index("main() {")]
    for step in ("docker logs", 'docker rm -f "$NAME"', 'mv -f "$DIR/settings.yml.prev" "$DIR/settings.yml"',
                 'docker rename "$NAME-prev" "$NAME"', 'docker start "$NAME"'):
        assert step in rollback, step
    assert "rolled back" in main and "rollback\n" in main


def test_searxng_health_check_is_bounded_and_reports_results():
    script = SEARXNG.read_text()
    wait = script[script.index("wait_healthy() {"):script.index("rollback() {")]
    assert "deadline=$((SECONDS + HEALTH_SECONDS))" in wait and "HEALTH_SECONDS=60" in script
    assert "--connect-timeout 2" in wait and "--max-time" in wait
    assert "$((left < 8 ? left : 8))" in wait
    check = script[script.index("check_answer() {"):script.index("wait_healthy() {")]
    assert 'isinstance(data.get("results"), list)' in check and "unresponsive_engines" in check
    assert "no results" in check and "file=sys.stderr" in check  # a warning only: the exit status stays 0


def test_searxng_container_has_log_pid_and_memory_limits():
    script = SEARXNG.read_text()
    for needed in ("--log-opt max-size=10m", "--log-opt max-file=3", "--pids-limit 256", "--memory 1g"):
        assert needed in script, needed
    assert script.index("--memory 1g") < script.index('-v "$DIR:/etc/searxng:ro"')  # options before the image


def test_the_install_smoke_tests_the_extractor_of_the_new_release():
    script = SCRIPT.read_text()
    imports = script.index('"$target/bin/python" -I -c "import sisyphos_gateway.api')
    smoke = script.index("sisyphos_gateway.extract text http://example.invalid/")
    assert imports < smoke < script.index("touch \"$target/.complete\"")
    assert 'die "extractor smoke test failed"' in script
    assert '"$target/bin/python" -I -m sisyphos_gateway.extract' in script
    sample = re.search(r"sample=\"\$\(printf '([^']*)' \{1\.\.(\d+)\}\)\"", script)
    assert sample and len(sample.group(1).replace("%.0s", "")) * int(sample.group(2)) >= 250
    assert "docker " not in script


def test_the_gateway_unit_denies_private_addresses_but_not_loopback():
    deny = unit("sisyphos-gateway.service")["IPAddressDeny"]
    assert len(deny) == 1
    ranges = deny[0].split()
    for needed in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "169.254.0.0/16",
                   "fc00::/7", "fe80::/10", "fec0::/10"):
        assert needed in ranges, needed
    assert not any(r.startswith(("127.", "::1", "0.0.0.0", "::/0")) for r in ranges)
    assert "IPAddressAllow" not in unit("sisyphos-gateway.service")
    text = (ROOT / "deploy" / "systemd" / "sisyphos-gateway.service").read_text()
    assert "SSRF" in text and "extractor" in text and "127.0.0.53" in text


# ---- behavioural tests: the real script is sourced and driven with a fake docker/curl/install/chown/openssl ----

FAKES = r'''
S="$FAKE_STATE"; mkdir -p "$S/c"
DIR="$FAKE_DIR"; LOCK="$S/lock"; HEALTH_SECONDS=1; HEALTH_SLEEP=0
require_root() { :; }
install() { mkdir -p "$DIR"; }
chown() { :; }
openssl() { echo 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef; }
mk() { mkdir -p "$S/c/$1"; echo "$2" > "$S/c/$1/state"; echo "$3" > "$S/c/$1/want"; }  # name state want
curl() {  # CURL_OK: all | none | old (only the container labelled "old") | new (any other)
    local want state=stopped
    [[ -d $S/c/$NAME ]] && { state=$(<"$S/c/$NAME/state"); want=$(<"$S/c/$NAME/want"); }
    [[ $state == running ]] || return 7
    case $CURL_OK in all) ;; old) [[ $want == old ]] || return 22 ;; new) [[ $want != old ]] || return 22 ;;
        *) return 22 ;; esac
    echo '{"results": [1]}'
}
docker() {
    local cmd=$1; shift
    case $cmd in
    pull) [[ ${PULL_FAIL:-} != 1 ]] ;;
    logs) return 0 ;;
    inspect)
        local fmt=""; if [[ $1 == --format ]]; then fmt=$2; shift 2; fi
        [[ -d $S/c/$1 ]] || return 1
        case $fmt in
        "") ;;
        *State.Running*) [[ $(<"$S/c/$1/state") == running ]] && echo true || echo false ;;
        *sisyphos.want*) cat "$S/c/$1/want" ;;
        *) echo "fake docker: unknown template $fmt" >&2; return 99 ;;
        esac ;;
    rename) [[ ${RENAME_FAIL:-} != 1 ]] || return 1; [[ -d $S/c/$1 && ! -e $S/c/$2 ]] || return 1; mv "$S/c/$1" "$S/c/$2" ;;
    stop) fire stop; [[ -d $S/c/$1 ]] || return 1; echo stopped > "$S/c/$1/state" ;;
    start) fire start; [[ -d $S/c/$1 ]] || return 1; echo running > "$S/c/$1/state" ;;
    rm) shift; [[ -d $S/c/$1 ]] || return 1; rm -rf "$S/c/$1" ;;
    run)
        [[ ${RUN_FAIL:-0} == 1 ]] && return 125
        local name="" want=""
        while (($#)); do
            case $1 in --name) name=$2; shift ;; --label) want=${2#sisyphos.want=}; shift ;; esac
            shift
        done
        [[ -n $name && ! -e $S/c/$name ]] || return 125
        mk "$name" running "$want" ;;
    *) echo "fake docker: unknown command $cmd" >&2; return 99 ;;
    esac
}
sleep() { local n; for n in ${INTERRUPT:-}; do kill -"$n" "$BASHPID"; done; }  # signals in the middle of the health check
fire() {  # once, when docker runs `$1` (start | stop): the signals in $SIGS, as a Ctrl-C would arrive
    local n; [[ ${SIG_ON:-} == "$1" && ! -e $S/fired ]] || return 0
    touch "$S/fired"; for n in $SIGS; do kill -"$n" "$BASHPID"; done
}
run_main() { set +e; (set -e; main); local rc=$?; set -e; return $rc; }
'''

OLD_SETTINGS = 'old settings\nserver:\n  secret_key: "%s"\n'
SECRET_A = "a" * 64
SECRET_B = "b" * 64


def drive(tmp_path: Path, body: str, curl_ok: str = "all", run_fail: bool = False, interrupt: str = "",
          sig_on: str = "", sigs: str = "", pull_fail: bool = False, rename_fail: bool = False):
    """Source the real script, define the fakes, run `body`; returns (result, containers, settings, prev exists)."""
    state, conf = tmp_path / "state", tmp_path / "conf"
    conf.mkdir()
    env = {**os.environ, "FAKE_STATE": str(state), "FAKE_DIR": str(conf), "CURL_OK": curl_ok,
           "RUN_FAIL": "1" if run_fail else "0", "INTERRUPT": interrupt,
           "SIG_ON": sig_on, "SIGS": sigs, "PULL_FAIL": "1" if pull_fail else "0",
           "RENAME_FAIL": "1" if rename_fail else "0"}
    program = f"source {shlex.quote(str(SEARXNG))}; {FAKES}\n{body}"
    result = subprocess.run(["bash", "-c", program], capture_output=True, text=True, env=env, cwd="/", timeout=60)
    containers = {}
    for d in sorted((state / "c").iterdir()) if (state / "c").exists() else []:
        containers[d.name] = ((d / "state").read_text().strip(), (d / "want").read_text().strip())
    settings, prev = conf / "settings.yml", conf / "settings.yml.prev"
    return (result, containers, settings.read_text() if settings.exists() else None, prev.exists())


def seed(conf_body: str, *containers: str) -> str:
    """Bash that pre-creates the settings file and containers `name:state:want`."""
    lines = [f"mkdir -p \"$DIR\"; printf %b {shlex.quote(conf_body)} > \"$DIR/settings.yml\""] if conf_body else []
    lines += ["mk " + " ".join(c.split(":")) for c in containers]
    return "\n".join(lines) + "\n"


def test_searxng_sourcing_the_script_runs_nothing_and_a_wrong_argument_dies():
    result = subprocess.run(["bash", "-c", f"source {shlex.quote(str(SEARXNG))}; type main require_root"],
                            capture_output=True, text=True, cwd="/")
    assert result.returncode == 0 and "is a function" in result.stdout and result.stderr == ""
    result = subprocess.run(["bash", "-c", f"source {shlex.quote(str(SEARXNG))}; require_root(){{ :; }}; main x"],
                            capture_output=True, text=True, cwd="/")
    assert result.returncode == 1 and "usage" in result.stderr


def test_searxng_fresh_install_starts_a_healthy_container(tmp_path):
    result, containers, settings, prev = drive(tmp_path, "run_main")
    assert result.returncode == 0, result.stderr
    assert list(containers) == ["sisyphos-searxng"] and containers["sisyphos-searxng"][0] == "running"
    assert f'secret_key: "{"0123456789abcdef" * 4}"' in settings and not prev


def test_searxng_failed_health_check_after_a_change_puts_the_old_container_and_settings_back(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="old")
    assert result.returncode != 0 and "rolled back" in result.stderr
    assert containers == {"sisyphos-searxng": ("running", "old")}
    assert settings == old.replace("\\n", "\n") and not prev


def test_searxng_failed_docker_run_after_a_change_puts_the_old_container_and_settings_back(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="old", run_fail=True)
    assert result.returncode != 0 and "docker run failed" in result.stderr
    assert containers == {"sisyphos-searxng": ("running", "old")}
    assert settings == old.replace("\\n", "\n") and not prev


def test_searxng_a_change_that_turns_healthy_replaces_the_old_container_and_keeps_its_secret(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="new")
    assert result.returncode == 0, result.stderr
    assert list(containers) == ["sisyphos-searxng"] and containers["sisyphos-searxng"][1] != "old"
    assert f'secret_key: "{SECRET_A}"' in settings and "old settings" not in settings and not prev


def test_searxng_unchanged_configuration_that_fails_health_is_not_removed(tmp_path):
    body = "run_main\nCURL_OK=none\nrun_main"
    result, containers, settings, prev = drive(tmp_path, body)
    assert result.returncode != 0 and "left as it is" in result.stderr
    assert list(containers) == ["sisyphos-searxng"] and containers["sisyphos-searxng"][0] == "running"
    assert settings is not None and not prev


def test_searxng_unchanged_configuration_that_is_healthy_is_left_alone(tmp_path):
    result, containers, settings, prev = drive(tmp_path, "run_main\nrun_main")
    assert result.returncode == 0 and "unchanged" in result.stdout
    assert list(containers) == ["sisyphos-searxng"] and not prev


def test_searxng_leftover_previous_container_is_restored_when_the_main_one_is_dead(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    dead = OLD_SETTINGS % SECRET_B
    for main_state in (None, "stopped"):
        sub = tmp_path / (main_state or "missing")
        sub.mkdir()
        containers = ["sisyphos-searxng-prev:stopped:old"]
        if main_state:
            containers.append(f"sisyphos-searxng:{main_state}:bad")
        body = (seed(dead, *containers)
                + f'printf %b {shlex.quote(old)} > "$DIR/settings.yml.prev"\nrun_main')
        # the restored container is unhealthy for the new configuration: it must stay as it was restored
        result, found, settings, prev = drive(sub, body, curl_ok="old")
        assert result.returncode != 0
        assert found == {"sisyphos-searxng": ("running", "old")}, main_state
        assert settings == old.replace("\\n", "\n") and not prev
        sub2 = tmp_path / ("ok-" + (main_state or "missing"))
        sub2.mkdir()
        result, found, settings, prev = drive(sub2, body, curl_ok="new")  # and the run proceeds when it is healthy
        assert result.returncode == 0, result.stderr
        assert list(found) == ["sisyphos-searxng"] and found["sisyphos-searxng"][1] not in ("old", "bad")
        assert f'secret_key: "{SECRET_A}"' in settings and not prev


def test_searxng_leftover_previous_container_is_removed_when_the_main_one_runs(tmp_path):
    cur = OLD_SETTINGS % SECRET_A
    body = (seed(cur, "sisyphos-searxng:running:cur", "sisyphos-searxng-prev:stopped:stale")
            + 'echo junk > "$DIR/settings.yml.prev"\nrun_main')
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="new")
    assert result.returncode == 0, result.stderr
    assert list(containers) == ["sisyphos-searxng"] and containers["sisyphos-searxng"][1] not in ("stale", "cur")
    assert f'secret_key: "{SECRET_A}"' in settings and not prev


# ---- install-gateway.sh: switch_release and rollback_release, driven with a fake systemctl and curl ----

SHA_OLD = "a" * 40
SHA_NEW = "b" * 40

GATEWAY_FAKES = r'''
T="$FAKE_T"; mkdir -p "$T"
PREFIX="$T/opt"; ETC="$T/etc"; STATE="$T/state"; UNIT_DIR="$T/units"; LOGROTATE_FILE="$T/logrotate/sisyphos-edge"
PAIR_LINK="$T/pair"; BACKUP_DIR="$T/disk/backup"; BACKUP_LINK="$T/backup-link"; REPAIR_RULE="$T/polkit/50-sisyphos-repair.rules"; SOCKET="$T/gateway.sock"; SRC="$T/src"; PROBE_SECONDS=1; PROBE_SLEEP=0
sleep() { :; }
as_service() { "$@"; }  # the real one is `runuser -u sisyphos --`, which needs root
[[ -n ${REAL_RECONCILE:-} ]] || { reconcile_devices() { return 0; }; list_devices_of() { echo "(stub)"; }; }
systemctl() {  # gw-state / edge-state: what `show -p ActiveState` says; gw-dead: the started gateway never answers
    echo "systemctl $*" >> "$T/calls"
    local unit=${@: -1}
    case $1 in
    show) if [[ $unit == sisyphos-edge ]]; then cat "$T/edge-state" 2>/dev/null || echo inactive
          else cat "$T/gw-state" 2>/dev/null || echo inactive; fi ;;
    stop) echo inactive > "$T/gw-state"; [[ -e $T/no-flush ]] || echo "+flushed" >> "$STATE/gateway.sqlite" ;;
    restart)
        if [[ $2 == sisyphos-edge ]]; then  # a unit with the broken sandbox does not start
            if grep -q broken-sandbox "$UNIT_DIR/sisyphos-edge.service"; then echo failed > "$T/edge-state"
            else echo active > "$T/edge-state"; fi
        else
            echo active > "$T/gw-state"  # the new release migrates the database; the old one leaves it alone
            [[ -e $T/no-flush ]] || { [[ $(readlink "$PREFIX/current") == "releases/$SHA_NEW" ]] && echo "+schema2" >> "$STATE/gateway.sqlite"; }
        fi ;;
    is-active) [[ $(cat "$T/edge-state" 2>/dev/null) == active ]] ;;
    esac
    return 0
}
curl() {
    if [[ "$*" == *"$EDGE_URL"* ]]; then  # a TLS client without a certificate gets HTTP 400 from a live edge
        [[ $(cat "$T/edge-state" 2>/dev/null) == active ]] || { echo 000; return 7; }
        echo 400; return 0
    fi
    [[ $(cat "$T/gw-state" 2>/dev/null) == active ]] || { echo 000; return 7; }
    if [[ -f $T/gw-dead ]] && { [[ ! -s $T/gw-dead ]] || grep -qx "$(readlink "$PREFIX/current")" "$T/gw-dead"; }; then
        echo 000; return 7  # an empty gw-dead: nothing answers; otherwise the releases listed in it do not
    fi
    if [[ -f $T/gw-500 ]]; then printf '{}\n500\n'; return 0; fi  # listening, but broken
    printf '{"error":{"code":"unauthorized","message":"x"}}\n401\n'
}
setup() {  # an installed old release with a database, units and config
    mkdir -p "$T/logrotate" "$PREFIX/releases/$SHA_OLD" "$ETC/edge" "$STATE" "$UNIT_DIR" "$SRC/deploy/systemd" "$SRC/deploy/logrotate"
    touch "$PREFIX/releases/$SHA_OLD/.complete"
    ln -sfn "releases/$SHA_OLD" "$PREFIX/current"
    echo old-host > "$ETC/host.env"; echo old-caps > "$ETC/capabilities.yaml"; echo old-nginx > "$ETC/edge/nginx.conf"
    echo new-host > "$ETC/host.env.new"; echo new-caps > "$ETC/capabilities.yaml.new"
    echo new-nginx > "$ETC/edge/nginx.conf.new"
    echo old-gw > "$UNIT_DIR/sisyphos-gateway.service"; echo old-edge > "$UNIT_DIR/sisyphos-edge.service"
    echo old-rot > "$LOGROTATE_FILE"
    echo new-gw > "$SRC/deploy/systemd/sisyphos-gateway.service"
    echo new-edge > "$SRC/deploy/systemd/sisyphos-edge.service"
    echo new-rot > "$SRC/deploy/logrotate/sisyphos-edge"
    [[ -e $STATE/gateway.sqlite ]] || { echo schema1 > "$STATE/gateway.sqlite"; chmod 0600 "$STATE/gateway.sqlite"; }
    mkdir -p "$PREFIX/releases/$SHA_NEW"; touch "$PREFIX/releases/$SHA_NEW/.complete"
}
'''


def gateway(tmp_path: Path, body: str, stdin: str = "", **env):
    """Source the real script, define the fakes, run `body`; returns (result, tree) with a view of the files."""
    program = f"source {shlex.quote(str(SCRIPT))}; SHA_OLD={SHA_OLD}; SHA_NEW={SHA_NEW}; {GATEWAY_FAKES}\n{body}"
    result = subprocess.run(["bash", "-c", program], capture_output=True, text=True, input=stdin, cwd="/",
                            env={**os.environ, "FAKE_T": str(tmp_path / "t"), **env}, timeout=60)
    return result, tmp_path / "t"


def calls(root: Path) -> list[str]:
    path = root / "calls"
    return path.read_text().splitlines() if path.exists() else []


def test_installing_a_new_release_saves_the_database_after_stopping_the_gateway(tmp_path):
    body = 'setup; echo active > "$T/gw-state"; echo active > "$T/edge-state"; echo hot > "$STATE/gateway.sqlite-journal"\n' \
           'switch_release "$SHA_NEW"'
    result, root = gateway(tmp_path, body)
    assert result.returncode == 0, result.stderr
    bundle = root / "opt" / "rollback"
    # the copy has what the stop flushed and nothing from the new release's migration
    assert (bundle / "gateway.sqlite").read_text() == "schema1\n+flushed\n"
    assert (root / "state" / "gateway.sqlite").read_text() == "schema1\n+flushed\n+schema2\n"
    assert (bundle / "gateway.sqlite-journal").read_text() == "hot\n"
    assert oct((bundle / "gateway.sqlite").stat().st_mode & 0o777) == "0o600"
    assert (bundle / "release").read_text() == f"releases/{SHA_OLD}\n" and (bundle / "database").read_text() == "present\n"
    assert (bundle / "host.env").read_text() == "old-host\n" and (bundle / "sisyphos-edge").read_text() == "old-rot\n"
    assert (bundle / "sisyphos-gateway.service").read_text() == "old-gw\n"
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"
    assert (root / "units" / "sisyphos-gateway.service").read_text() == "new-gw\n"
    assert [c for c in calls(root) if "gateway" in c or c.endswith("daemon-reload")] == [
        "systemctl show -p ActiveState --value sisyphos-gateway", "systemctl stop sisyphos-gateway",
        "systemctl daemon-reload", "systemctl restart sisyphos-gateway"]
    assert "systemctl restart sisyphos-edge" in calls(root) and "the gateway answers" in result.stdout
    assert "--rollback" in result.stdout


def test_a_gateway_that_does_not_answer_after_the_switch_fails_the_install(tmp_path):
    body = 'setup; echo active > "$T/gw-state"; touch "$T/gw-dead"; switch_release "$SHA_NEW"'
    result, root = gateway(tmp_path, body)
    assert result.returncode != 0
    assert "journalctl -u sisyphos-gateway" in result.stderr and "--rollback" in result.stderr
    assert (root / "opt" / "rollback" / "gateway.sqlite").read_text() == "schema1\n+flushed\n"


def test_a_crash_looping_gateway_counts_as_running_and_is_started_again(tmp_path):
    for state in ("activating", "failed"):
        sub = tmp_path / state
        body = f'setup; echo {state} > "$T/gw-state"; switch_release "$SHA_NEW"'
        result, root = gateway(sub, body)
        assert result.returncode == 0, result.stderr
        assert "systemctl restart sisyphos-gateway" in calls(root)


def test_a_gateway_that_was_stopped_stays_stopped_but_its_database_is_saved(tmp_path):
    result, root = gateway(tmp_path, 'setup; switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert not [c for c in calls(root) if " stop " in c or " restart " in c or " start " in c]
    assert (root / "opt" / "rollback" / "gateway.sqlite").read_text() == "schema1\n"
    assert "stays stopped" in result.stdout and os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"


def test_reinstalling_the_same_release_keeps_the_older_bundle_and_does_not_stop_the_gateway(tmp_path):
    body = ('setup; mkdir -p "$PREFIX/rollback"; echo older > "$PREFIX/rollback/release"; '
            'echo active > "$T/gw-state"; switch_release "$SHA_OLD"')
    result, root = gateway(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert (root / "opt" / "rollback" / "release").read_text() == "older\n"
    assert "systemctl stop sisyphos-gateway" not in calls(root)
    assert "systemctl restart sisyphos-gateway" in calls(root)


def test_an_install_that_dies_after_stopping_the_gateway_starts_it_again(tmp_path):
    body = 'setup; echo active > "$T/gw-state"; save_bundle() { return 1; }\ntrap cleanup EXIT\nswitch_release "$SHA_NEW"'
    result, root = gateway(tmp_path, body)
    assert result.returncode != 0
    assert calls(root).count("systemctl restart sisyphos-gateway") == 1
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_OLD}"  # nothing was switched
    assert "starting the gateway again" in result.stderr


def upgraded(extra: str = "") -> str:
    return ('setup; echo active > "$T/gw-state"; echo active > "$T/edge-state"; switch_release "$SHA_NEW" > /dev/null\n'
            'echo "+written-after-upgrade" >> "$STATE/gateway.sqlite"\n' + extra)


def test_rollback_without_a_bundle_refuses_and_changes_nothing(tmp_path):
    result, root = gateway(tmp_path, 'setup; rollback_release', stdin="yes\n")
    assert result.returncode != 0 and "no rollback bundle" in result.stderr
    assert calls(root) == [] and (root / "state" / "gateway.sqlite").read_text() == "schema1\n"


def test_rollback_asks_first_and_names_the_loss(tmp_path):
    result, root = gateway(tmp_path, upgraded("rollback_release"), stdin="no\n")
    assert result.returncode != 0 and "not confirmed" in result.stderr
    assert "messages and conversations written since then are lost" in result.stdout
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"
    assert "+written-after-upgrade" in (root / "state" / "gateway.sqlite").read_text()


def test_rollback_puts_files_database_and_release_back_and_probes(tmp_path):
    result, root = gateway(tmp_path, upgraded("before=$(grep -c . \"$T/calls\"); rollback_release"), stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert (root / "state" / "gateway.sqlite").read_text() == "schema1\n+flushed\n"
    assert oct((root / "state" / "gateway.sqlite").stat().st_mode & 0o777) == "0o600"
    after = next((root / "opt" / "rolled-back").glob("*/gateway.sqlite")).read_text()
    assert "+written-after-upgrade" in after  # what the rollback replaces is kept
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_OLD}"
    assert (root / "etc" / "host.env").read_text() == "old-host\n"
    assert (root / "etc" / "edge" / "nginx.conf").read_text() == "old-nginx\n"
    assert (root / "units" / "sisyphos-gateway.service").read_text() == "old-gw\n"
    assert (root / "logrotate" / "sisyphos-edge").read_text() == "old-rot\n"
    assert "the gateway answers" in result.stdout and "Rolled back" in result.stdout


def test_rollback_leaves_a_stopped_gateway_stopped_and_probes_a_dead_one(tmp_path):
    body = 'setup; switch_release "$SHA_NEW" > /dev/null; rollback_release'
    result, root = gateway(tmp_path, body, stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert "stays stopped" in result.stdout and calls(root).count("systemctl restart sisyphos-gateway") == 0
    sub = tmp_path / "dead"
    result, root = gateway(sub, upgraded('touch "$T/gw-dead"; rollback_release'), stdin="yes\n")
    assert result.returncode != 0 and "journalctl" in result.stderr


def test_rollback_refuses_a_bundle_without_a_database_record_or_an_installed_release(tmp_path):
    result, _ = gateway(tmp_path, upgraded('rm "$PREFIX/rollback/database"; rollback_release'), stdin="yes\n")
    assert result.returncode != 0 and "older installer" in result.stderr
    sub = tmp_path / "gone"
    result, _ = gateway(sub, upgraded('rm "$PREFIX/releases/$SHA_OLD/.complete"; rollback_release'), stdin="yes\n")
    assert result.returncode != 0 and "not an installed release" in result.stderr


def test_the_script_accepts_rollback_as_its_only_option():
    script = SCRIPT.read_text()
    assert '$1 == --rollback' in script and "--rollback" in script[:script.index("set -euo")]
    result = subprocess.run(["bash", str(SCRIPT), "--rollback"], capture_output=True, text=True, cwd="/")
    assert result.returncode != 0 and "sudo" in result.stderr


def test_searxng_a_leftover_new_container_that_is_not_healthy_never_replaces_the_old_one(tmp_path):
    # an interrupted run: the new container is running, the old one is stopped beside it, the new one is bad
    old = OLD_SETTINGS % SECRET_A
    bad = OLD_SETTINGS % SECRET_B
    body = (seed(bad, "sisyphos-searxng:running:bad", "sisyphos-searxng-prev:stopped:old")
            + f'printf %b {shlex.quote(old)} > "$DIR/settings.yml.prev"\nrun_main')
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="old")
    assert result.returncode != 0
    assert containers == {"sisyphos-searxng": ("running", "old")}
    assert settings == old.replace("\\n", "\n") and not prev


def test_searxng_a_leftover_new_container_that_is_healthy_replaces_the_old_one(tmp_path):
    cur = OLD_SETTINGS % SECRET_A
    body = (seed(cur, "sisyphos-searxng:running:cur", "sisyphos-searxng-prev:stopped:old")
            + 'echo junk > "$DIR/settings.yml.prev"\nrun_main')
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="all")
    assert result.returncode == 0, result.stderr
    assert list(containers) == ["sisyphos-searxng"] and containers["sisyphos-searxng"][1] != "old" and not prev


def test_searxng_a_signal_during_the_health_check_puts_the_old_container_back(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    for signal, code in (("INT", 130), ("TERM", 143)):
        sub = tmp_path / signal
        sub.mkdir()
        result, containers, settings, prev = drive(sub, body, curl_ok="none", interrupt=signal)
        assert result.returncode == code, (signal, result.returncode, result.stderr)
        assert containers == {"sisyphos-searxng": ("running", "old")}, signal
        assert settings == old.replace("\\n", "\n") and not prev


def test_searxng_a_signal_while_the_configuration_is_unchanged_leaves_the_container_alone(tmp_path):
    body = "run_main\nINTERRUPT=INT\nCURL_OK=none\nrun_main"
    result, containers, settings, prev = drive(tmp_path, body)
    assert result.returncode == 130
    assert list(containers) == ["sisyphos-searxng"] and containers["sisyphos-searxng"][0] == "running"


def test_the_panel_stops_quickly_while_a_live_stream_is_open():
    line = next(l for l in (ROOT / "llama-swap-admin.service").read_text().splitlines() if l.startswith("ExecStart="))
    assert "--timeout-graceful-shutdown 3" in line


def test_the_edge_unit_is_sandboxed_and_its_root_master_keeps_only_what_nginx_needs():
    edge = unit("sisyphos-edge.service")
    for name in ("NoNewPrivileges", "PrivateTmp", "PrivateDevices", "ProtectHome", "ProtectKernelTunables",
                 "ProtectKernelModules", "ProtectKernelLogs", "ProtectControlGroups", "ProtectClock",
                 "ProtectHostname", "RestrictSUIDSGID", "RestrictNamespaces", "RestrictRealtime",
                 "LockPersonality", "MemoryDenyWriteExecute", "RemoveIPC"):
        assert edge[name] == ["yes"], name
    assert edge["ProtectSystem"] == ["strict"] and edge["ProtectProc"] == ["invisible"] and edge["ProcSubset"] == ["pid"]
    assert edge["SystemCallArchitectures"] == ["native"] and edge["SystemCallFilter"] == ["@system-service"]
    assert edge["RestrictAddressFamilies"] == ["AF_UNIX AF_INET AF_INET6"]
    # root master: chown its temp dirs and logs, open files that now belong to www-data, drop to www-data, signal workers
    assert sorted(edge["CapabilityBoundingSet"][0].split()) == sorted(
        ["CAP_CHOWN", "CAP_DAC_OVERRIDE", "CAP_SETUID", "CAP_SETGID", "CAP_KILL"])
    assert "AmbientCapabilities" not in edge and edge["UMask"] == ["0027"]
    assert edge["RuntimeDirectory"] == ["sisyphos-edge"] and edge["LogsDirectory"] == ["sisyphos-edge"]
    for path in re.findall(r"/\S+", " ".join(edge.get("ReadWritePaths", []))):
        assert path.startswith(("/run/sisyphos-edge", "/var/log/sisyphos-edge")), path


# ---- install-panel.sh: update_panel driven with a fake systemctl, curl, systemd-analyze and pip ----

PANEL_SCRIPT = ROOT / "deploy" / "install-panel.sh"

PANEL_FAKES = r'''
T="$FAKE_T"; mkdir -p "$T"
PANEL="$T/opt"; UNIT="$T/llama-swap-admin.service"; BACKUP="$T/backup/panel-previous"; PROBE_SECONDS=1; PROBE_SLEEP=0
sleep() { :; }
systemctl() { echo "systemctl $*" >> "$T/calls"; [[ $1 == restart ]] && echo "$(<"$PANEL/app.py")" > "$T/running"; return 0; }
systemd-analyze() { echo "systemd-analyze $*" >> "$T/calls"; }
getent() { [[ $1 == group && -f "$T/has-group" ]]; }
groupadd() { echo "groupadd $*" >> "$T/calls"; }
curl() {  # the panel answers with 200 when the app it runs has "good" in it, with 500 when it has "answers500"
    local args="$*"
    [[ -f $T/running ]] || { echo 000; return 7; }
    if [[ $args == *api/status* && -f $T/llama-down ]]; then echo 503; return 0; fi  # needs llama-swap
    if grep -q answers500 "$T/running"; then echo 500; elif grep -q good "$T/running"; then echo 200
    else echo 000; return 7; fi
}
setup() {
    mkdir -p "$PANEL/venv/bin" "$T/backup" "$T/new/admin/tests" "$T/state"
    ln -s "$(command -v python3)" "$PANEL/venv/bin/python"
    printf '#!/bin/bash\necho "pip $*" >> "%s/calls"\n' "$T" > "$PANEL/venv/bin/pip"; chmod +x "$PANEL/venv/bin/pip"
    echo 'x = "good-old"' > "$PANEL/app.py"; echo old-js > "$PANEL/app.js"; echo gone-soon > "$PANEL/removed.py"
    echo "fastapi==1" > "$PANEL/requirements.txt"; echo keep > "$T/state/observations.sqlite"
    printf '[Service]\nEnvironment="LLAMA_ADMIN_PANEL_HOSTS=10.10.10.10,my-real-host"\nExecStart=old\n' > "$UNIT"
    echo 'x = "good-new"' > "$T/new/admin/app.py"; echo new-js > "$T/new/admin/app.js"; echo added > "$T/new/admin/extra.py"
    echo "fastapi==1" > "$T/new/admin/requirements.txt"; echo fixture > "$T/new/admin/tests/data"
    printf '[Service]\nEnvironment="LLAMA_ADMIN_PANEL_HOSTS=10.10.10.10,placeholder.example"\nExecStart=new\n' \
        > "$T/new/llama-swap-admin.service"
    echo "$(<"$PANEL/app.py")" > "$T/running"  # the old panel is running
}
'''


def panel(tmp_path: Path, body: str):
    program = f"source {shlex.quote(str(PANEL_SCRIPT))}; {PANEL_FAKES}\n{body}"
    result = subprocess.run(["bash", "-c", program], capture_output=True, text=True, cwd="/", timeout=60,
                            env={**os.environ, "FAKE_T": str(tmp_path / "t")})
    return result, tmp_path / "t"


def test_a_panel_update_installs_the_files_and_keeps_the_venv_the_state_and_the_hosts_line(tmp_path):
    result, root = panel(tmp_path, 'setup; update_panel "$T/new"')
    assert result.returncode == 0, result.stderr
    opt = root / "opt"
    assert (opt / "app.py").read_text() == 'x = "good-new"\n' and (opt / "extra.py").read_text() == "added\n"
    assert not (opt / "tests").exists() and not list(opt.glob(".*.new"))  # only top-level files, no temp leftovers
    backup = root / "backup" / "panel-previous"
    assert (backup / "files" / "app.py").read_text() == 'x = "good-old"\n' and (backup / "files" / "removed.py").exists()
    assert "my-real-host" in (backup / "llama-swap-admin.service").read_text()
    unit_text = (root / "llama-swap-admin.service").read_text()
    assert "ExecStart=new" in unit_text and "my-real-host" in unit_text and "placeholder.example" not in unit_text
    assert not [c for c in calls(root) if c.startswith("pip")]  # requirements.txt did not change
    assert "systemctl restart llama-swap-admin" in calls(root)
    assert (root / "state" / "observations.sqlite").read_text() == "keep\n"
    assert not any("llama-swap.service" in c or "/etc/llama-swap" in c for c in calls(root))


def test_a_panel_update_installs_new_pins_only_when_requirements_changed(tmp_path):
    body = 'setup; echo "fastapi==2" > "$T/new/admin/requirements.txt"; update_panel "$T/new"'
    result, root = panel(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert [c for c in calls(root) if c.startswith("pip")] == [
        f"pip install --disable-pip-version-check -r {root}/opt/requirements.txt"]


def test_a_panel_that_does_not_answer_gets_the_previous_files_unit_and_pins_back(tmp_path):
    body = ('setup; echo "fastapi==2" > "$T/new/admin/requirements.txt"; echo \'x = "broken"\' > "$T/new/admin/app.py"\n'
            'trap cleanup EXIT\nupdate_panel "$T/new"')
    result, root = panel(tmp_path, body)
    assert result.returncode != 0 and "does not answer" in result.stderr
    assert "the previous panel answers again" in result.stderr
    opt = root / "opt"
    assert (opt / "app.py").read_text() == 'x = "good-old"\n' and (opt / "app.js").read_text() == "old-js\n"
    assert (opt / "requirements.txt").read_text() == "fastapi==1\n"
    assert not (opt / "extra.py").exists() and (opt / "removed.py").exists()
    assert "my-real-host" in (root / "llama-swap-admin.service").read_text()
    assert "ExecStart=old" in (root / "llama-swap-admin.service").read_text()
    assert calls(root).count("systemctl restart llama-swap-admin") == 2
    assert len([c for c in calls(root) if c.startswith("pip")]) == 2  # new pins, then the old ones again


def test_a_failure_while_installing_also_puts_the_previous_panel_back(tmp_path):
    body = ('setup; install_files() { echo half > "$PANEL/app.py"; INSTALLED=(app.py); return 1; }\n'
            'trap cleanup EXIT\nupdate_panel "$T/new"')
    result, root = panel(tmp_path, body)
    assert result.returncode != 0
    assert (root / "opt" / "app.py").read_text() == 'x = "good-old"\n'


def test_a_new_python_file_that_does_not_parse_is_refused_before_anything_changes(tmp_path):
    body = 'setup; echo "def (" > "$T/new/admin/app.py"; update_panel "$T/new"'
    result, root = panel(tmp_path, body)
    assert result.returncode != 0 and "app.py does not parse" in result.stderr
    assert (root / "opt" / "app.py").read_text() == 'x = "good-old"\n'
    assert not (root / "backup" / "panel-previous").exists() and "systemctl restart llama-swap-admin" not in calls(root)


FIRST = r'''setup; rm -rf "$PANEL" "$UNIT" "$T/running"; ROUTER_ETC="$T/etc"; RULE="$T/rule"; DOWNLOADS="$T/downloads"
echo rule > "$T/new/49-llama-swap-admin.rules"
install() { local arguments=(); while (($#)); do case $1 in -o|-g) shift 2 ;; *) arguments+=("$1"); shift ;; esac; done; command install "${arguments[@]}"; }
'''


MAKES_VENV = r'''mkdir "$ROUTER_ETC"
/usr/bin/python3() {  # -I -m venv <folder>
    mkdir -p "$4/bin"; ln -s "$(type -P python3)" "$4/bin/python"
    printf '#!/bin/bash\necho "pip $*" >> "%s/calls"; [[ ! -e %s/no-network ]]\n' "$T" "$T" > "$4/bin/pip"; chmod +x "$4/bin/pip"
}
'''


def test_the_first_panel_on_a_machine(tmp_path):
    result, root = panel(tmp_path, FIRST + MAKES_VENV + 'update_panel "$T/new"')
    assert result.returncode == 0, result.stderr
    assert (root / "opt/app.py").read_text() == 'x = "good-new"\n' and (root / "rule").read_text() == "rule\n"
    done = calls(root)
    pins = next(i for i, call in enumerate(done) if call.startswith("pip install"))
    verified = next(i for i, call in enumerate(done) if call.startswith("systemd-analyze verify"))
    assert pins < verified < done.index("systemctl restart llama-swap-admin")  # the check wants the unit's program there
    assert "systemctl enable llama-swap-admin" in done and "placeholders" in result.stdout
    assert "placeholder.example" in (root / "llama-swap-admin.service").read_text()


def test_a_first_panel_that_was_cut_short_starts_over(tmp_path):
    body = FIRST + MAKES_VENV + 'touch "$T/no-network"; (update_panel "$T/new") || true; rm -rf "$T/no-network" "$PANEL/venv" "$T/new/verify"; update_panel "$T/new"'
    result, root = panel(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert (root / "opt/app.py").read_text() == 'x = "good-new"\n'


def test_a_panel_without_a_router_points_to_its_installer(tmp_path):
    result, root = panel(tmp_path, FIRST + 'update_panel "$T/new"')
    assert result.returncode != 0 and "deploy/install-router.sh" in result.stderr
    assert not (root / "opt").exists() and calls(root) == []


def test_a_panel_update_creates_the_doctors_group_before_the_panel_needs_it(tmp_path):
    result, root = panel(tmp_path, 'setup; update_panel "$T/new"')
    assert result.returncode == 0, result.stderr
    made = calls(root).index("groupadd --system sisyphos-doctor")
    assert made < calls(root).index("systemctl restart llama-swap-admin")


def test_a_panel_update_leaves_an_existing_doctors_group_alone(tmp_path):
    result, root = panel(tmp_path, 'setup; touch "$T/has-group"; update_panel "$T/new"')
    assert result.returncode == 0, result.stderr
    assert not [c for c in calls(root) if c.startswith("groupadd")]


def test_the_panel_may_open_the_doctors_socket_whichever_installer_makes_its_group():
    lines = (ROOT / "llama-swap-admin.service").read_text().splitlines()
    assert [l for l in lines if l.startswith("SupplementaryGroups=")] == ["SupplementaryGroups=sisyphos-doctor"]
    # useradd --user-group refuses a group that is there already
    gateway = SCRIPT.read_text()
    assert "if getent group sisyphos-doctor >/dev/null; then group=(--gid sisyphos-doctor); fi" in gateway
    assert 'useradd --system "${group[@]}" --home-dir /nonexistent' in gateway


def test_the_panel_installer_has_the_standard_shape_and_never_touches_the_router():
    script = PANEL_SCRIPT.read_text()
    assert script.startswith("#!/usr/bin/env bash\n") and "set -euo pipefail" in script and os.access(PANEL_SCRIPT, os.X_OK)
    assert script.rstrip().splitlines()[-1] == 'if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi'
    assert 'cmp -s - "$SCRIPT"' in script and "^[0-9a-f]{40}$" in script and "flock -n 9" in script
    assert "contains links or special files" in script and 'as_owner git -C "$REPO" archive' in script
    assert not re.search(r"(?m)^\s*(?!as_owner)\S.*\bgit -C\b", script.replace("as_owner() {", "")
                         .replace("# ", "#"))
    code = "\n".join(l for l in script.splitlines() if not l.lstrip().startswith("#"))
    for forbidden in ("/etc/llama-swap/", "/var/lib/llama-swap", "restart llama-swap.service", "usr/local/bin/llama-swap"):
        assert forbidden not in code, forbidden
    assert "http://127.0.0.1:11435/api/backend-options" in script
    result = subprocess.run(["bash", str(PANEL_SCRIPT)], capture_output=True, text=True, cwd="/")
    assert result.returncode != 0 and "sudo" in result.stderr


def test_run_connections_does_not_depend_on_the_working_directory():
    script = (ROOT / "run_connections.sh").read_text()
    assert "llama-swap-migration" not in script and "mnt/2tb_ssd" not in script
    assert '--app-dir "$here/admin"' in script and '"$here/test_connections.py"' in script
    assert (ROOT / "test_connections.py").is_file()
    subprocess.run(["bash", "-n", str(ROOT / "run_connections.sh")], check=True)


def test_the_ci_workflow_is_read_only_and_pins_every_action_to_a_commit():
    import yaml

    path = ROOT / ".github" / "workflows" / "tests.yml"
    workflow = yaml.safe_load(path.read_text())
    assert workflow["permissions"] == {"contents": "read"}
    assert set(workflow[True]) == {"push", "pull_request"}  # YAML reads the key `on` as True
    assert set(workflow["jobs"]) == {"gateway", "panel", "android"}
    uses = re.findall(r"(?m)^\s*-?\s*uses:\s*(\S+)", path.read_text())
    assert uses
    for action in uses:
        assert re.fullmatch(r"[\w./-]+@[0-9a-f]{40}", action), action
    text = path.read_text()
    assert "--require-hashes" in text and 'python-version: "3.12"' in text
    assert "java-version: \"21\"" in text  # Robolectric's SDK 36 images need Java 21; the project builds with it
    assert "testDebugUnitTest assembleDebug" in text and "cache: pip" in text


def test_no_tracked_file_names_the_tailnet():
    """A Tailscale address (100.65-127.x.x) or a tailnet host name (a name under the ts dot net domain, but the placeholder)."""
    files = subprocess.run(["git", "-C", str(ROOT), "ls-files", "-z"], capture_output=True, check=True).stdout
    pattern = re.compile(rb"\b100\.(?:6[5-9]|[7-9]\d|1[01]\d|12[0-7])\.\d+\.\d+\b|[\w-]+\.ts\.net")
    offenders = []
    for name in files.split(b"\0"):
        path = ROOT / name.decode()
        if name and path.is_file():
            for match in pattern.findall(path.read_bytes()):
                if match != b"TAILNET_NAME.ts.net":
                    offenders.append((name.decode(), len(match)))  # never print the value itself
    assert offenders == []


@pytest.mark.skipif(shutil.which("systemd-analyze") is None, reason="systemd-analyze is not installed")
def test_a_panel_update_hands_the_real_systemd_analyze_a_unit_it_accepts(tmp_path):
    body = ('setup; unset -f systemd-analyze\n'
            'printf \'[Service]\\nEnvironment="LLAMA_ADMIN_PANEL_HOSTS=a,placeholder"\\nExecStart=/bin/true\\n\' '
            '> "$T/new/llama-swap-admin.service"\nupdate_panel "$T/new"')
    result, root = panel(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert "Failed to prepare filename" not in result.stderr


EDGE_RUNNING = 'echo active > "$T/edge-state"; '


def test_a_changed_edge_unit_restarts_the_running_edge_and_checks_it(tmp_path):
    result, root = gateway(tmp_path, "setup; " + EDGE_RUNNING + 'switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert "systemctl restart sisyphos-edge" in calls(root) and "systemctl reload sisyphos-edge" not in calls(root)
    assert "the edge answers" in result.stdout


def test_an_unchanged_edge_unit_is_only_reloaded(tmp_path):
    body = "setup; " + EDGE_RUNNING + 'cp "$UNIT_DIR/sisyphos-edge.service" "$SRC/deploy/systemd/"\nswitch_release "$SHA_NEW"'
    result, root = gateway(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert "systemctl reload sisyphos-edge" in calls(root) and "systemctl restart sisyphos-edge" not in calls(root)


def test_a_stopped_edge_stays_stopped_even_when_its_unit_changed(tmp_path):
    result, root = gateway(tmp_path, 'setup; switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert not [c for c in calls(root) if c.endswith("sisyphos-edge") and "show" not in c and "is-active" not in c]
    assert (root / "units" / "sisyphos-edge.service").read_text() == "new-edge\n"


def test_an_edge_that_does_not_come_up_with_the_new_unit_gets_the_previous_unit_back(tmp_path):
    body = ("setup; " + EDGE_RUNNING + 'echo broken-sandbox > "$SRC/deploy/systemd/sisyphos-edge.service"\n'
            'switch_release "$SHA_NEW"')
    result, root = gateway(tmp_path, body)
    assert result.returncode != 0
    assert "EDGE" in result.stderr and "previous edge unit is back" in result.stderr
    assert (root / "units" / "sisyphos-edge.service").read_text() == "old-edge\n"
    assert calls(root).count("systemctl restart sisyphos-edge") == 2
    assert (root / "edge-state").read_text().strip() == "active"
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"  # the rest of the release stays
    assert (root / "units" / "sisyphos-gateway.service").read_text() == "new-gw\n"


def test_an_edge_that_stays_down_even_with_the_previous_unit_is_reported_as_down(tmp_path):
    body = ("setup; " + EDGE_RUNNING + 'echo broken-sandbox > "$SRC/deploy/systemd/sisyphos-edge.service"\n'
            'echo broken-sandbox-before > "$UNIT_DIR/sisyphos-edge.service"\nswitch_release "$SHA_NEW"')
    result, root = gateway(tmp_path, body)
    assert result.returncode != 0 and "THE EDGE IS DOWN" in result.stderr


def test_rollback_restarts_a_running_edge_whose_unit_changes_and_leaves_a_stopped_one(tmp_path):
    result, root = gateway(tmp_path, upgraded("rollback_release"), stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert calls(root).count("systemctl restart sisyphos-edge") == 2  # the install, then the rollback
    assert (root / "units" / "sisyphos-edge.service").read_text() == "old-edge\n"
    sub = tmp_path / "stopped"
    body = 'setup; switch_release "$SHA_NEW" > /dev/null; rollback_release'
    result, root = gateway(sub, body, stdin="yes\n")
    assert result.returncode == 0, result.stderr
    assert "systemctl restart sisyphos-edge" not in calls(root)


def test_a_second_rollback_is_refused_and_keeps_the_copy_of_what_was_written_after_the_upgrade(tmp_path):
    body = upgraded("rollback_release > /dev/null") 
    first, root = gateway(tmp_path, body, stdin="yes\n")
    assert first.returncode == 0, first.stderr
    saved = next((root / "opt" / "rolled-back").glob("*/gateway.sqlite"))
    assert "+written-after-upgrade" in saved.read_text()
    result, root = gateway(tmp_path, "rollback_release", stdin="yes\n")  # same tree: the bundle is still there
    assert result.returncode != 0 and "already" in result.stderr
    assert "+written-after-upgrade" in saved.read_text()
    assert (root / "state" / "gateway.sqlite").read_text() == "schema1\n+flushed\n"


def test_a_new_upgrade_after_a_rollback_keeps_the_copy_taken_by_the_rollback(tmp_path):
    body = upgraded('rollback_release > /dev/null\n'
                    'echo h > "$ETC/host.env.new"; echo c > "$ETC/capabilities.yaml.new"; echo n > "$ETC/edge/nginx.conf.new"\n'
                    'switch_release "$SHA_NEW" > /dev/null')
    result, root = gateway(tmp_path, body, stdin="yes\n")
    assert result.returncode == 0, result.stderr
    saved = list((root / "opt" / "rolled-back").glob("*/gateway.sqlite"))
    assert len(saved) == 1 and "+written-after-upgrade" in saved[0].read_text()


def test_the_edge_probe_in_the_script_uses_the_arguments_the_edge_test_runs_for_real():
    script = SCRIPT.read_text()
    assert "curl -sk -o /dev/null -w '%{http_code}' --connect-timeout 2 --max-time 5 \"$EDGE_URL\"" in script



# ---- round 2: a dropped terminal, release marks, SearXNG signals, panel settings and probe ----


def hangup_run(program: str, marker: Path, env: dict) -> int:
    """Run `program` in bash on a real pseudo-terminal, hang the terminal up once `marker` exists; exit code."""
    pid, fd = pty.fork()
    if pid == 0:
        os.execvpe("bash", ["bash", "-c", program], env)
    end = time.monotonic() + 15
    while not marker.exists() and time.monotonic() < end:
        time.sleep(0.05)
    time.sleep(0.2)
    os.close(fd)  # the ssh session dies: SIGHUP, and every later write to the terminal fails
    _, status = os.waitpid(pid, 0)
    return os.waitstatus_to_exitcode(status)


def test_a_hangup_while_the_gateway_is_stopped_still_starts_it_again(tmp_path):
    body = ('setup; echo active > "$T/gw-state"; set_traps\n'
            'save_bundle() { touch "$T/saving"; command sleep 5; }\nswitch_release "$SHA_NEW"')
    program = (f"source {shlex.quote(str(SCRIPT))}; SHA_OLD={SHA_OLD}; SHA_NEW={SHA_NEW}; {GATEWAY_FAKES}\n"
               + body.replace("\\n", "\n"))
    root = tmp_path / "t"
    code = hangup_run(program, root / "saving", {**os.environ, "FAKE_T": str(root)})
    assert code != 0
    assert "systemctl restart sisyphos-gateway" in calls(root)


def test_a_hangup_while_the_panel_is_half_updated_puts_the_previous_panel_back(tmp_path):
    body = ('setup; set_traps\ninstall_files() { echo half > "$PANEL/app.py"; INSTALLED=(app.py); touch "$T/saving"; '
            'command sleep 5; }\nupdate_panel "$T/new"')
    program = f"source {shlex.quote(str(PANEL_SCRIPT))}; {PANEL_FAKES}\n{body}"
    root = tmp_path / "t"
    code = hangup_run(program, root / "saving", {**os.environ, "FAKE_T": str(root)})
    assert code != 0
    assert (root / "opt" / "app.py").read_text() == 'x = "good-old"\n'
    assert "systemctl restart llama-swap-admin" in calls(root)


def test_every_installer_handles_hup_like_int_and_term():
    for path in (SCRIPT, PANEL_SCRIPT, SEARXNG, ROOT / "deploy/install-router.sh"):
        text = path.read_text()
        assert "HUP" in text and "129" in text, path.name


def test_a_release_is_marked_good_only_after_its_probe_passed(tmp_path):
    result, root = gateway(tmp_path, 'setup; echo active > "$T/gw-state"; switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert (root / "opt" / "releases" / SHA_NEW / ".good").exists()
    sub = tmp_path / "dead"
    result, root = gateway(sub, 'setup; echo active > "$T/gw-state"; touch "$T/gw-dead"; switch_release "$SHA_NEW"')
    assert result.returncode != 0 and not (root / "opt" / "releases" / SHA_NEW / ".good").exists()


def test_a_failed_upgrade_does_not_replace_the_bundle_of_the_last_release_that_worked(tmp_path):
    sha_c = "c" * 40
    body = ('setup; echo active > "$T/gw-state"; echo "releases/$SHA_NEW" > "$T/gw-dead"\n'
            '( switch_release "$SHA_NEW" ) || true\n'  # A -> B: B never answers, and is never marked
            f'mkdir -p "$PREFIX/releases/{sha_c}"; touch "$PREFIX/releases/{sha_c}/.complete"\n'
            'echo h > "$ETC/host.env.new"; echo c > "$ETC/capabilities.yaml.new"; echo n > "$ETC/edge/nginx.conf.new"\n'
            f'switch_release {sha_c}')
    result, root = gateway(tmp_path, body.replace("\\n", "\n"))
    assert result.returncode == 0, result.stderr
    bundle = root / "opt" / "rollback"
    assert (bundle / "release").read_text() == f"releases/{SHA_OLD}\n"
    assert (bundle / "gateway.sqlite").read_text() == "schema1\n+flushed\n"  # from before B migrated it
    assert "not known to have worked" in result.stderr


def test_a_release_without_a_mark_counts_as_good_when_the_gateway_answers_before_it_is_stopped(tmp_path):
    # the live server's release was installed by the old script: no mark, but it works
    body = ('setup; echo active > "$T/gw-state"; mkdir -p "$PREFIX/rollback"; echo releases/old-bundle > "$PREFIX/rollback/release"\n'
            'switch_release "$SHA_NEW"')
    result, root = gateway(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert (root / "opt" / "rollback" / "release").read_text() == f"releases/{SHA_OLD}\n"
    assert (root / "opt" / "releases" / SHA_OLD / ".good").exists()


def test_a_marked_release_replaces_the_bundle_even_if_it_does_not_answer_right_now(tmp_path):
    body = ('setup; touch "$PREFIX/releases/$SHA_OLD/.good"; mkdir -p "$PREFIX/rollback"; echo older > "$PREFIX/rollback/release"\n'
            'switch_release "$SHA_NEW"')
    result, root = gateway(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert (root / "opt" / "rollback" / "release").read_text() == f"releases/{SHA_OLD}\n"


def test_a_failed_edge_reload_is_reported_and_fails_the_install(tmp_path):
    body = ('setup; echo active > "$T/edge-state"; cp "$UNIT_DIR/sisyphos-edge.service" "$SRC/deploy/systemd/"\n'
            'systemctl() { [[ $1 == reload ]] && return 1; command true; }\nswitch_release "$SHA_NEW"')
    result, root = gateway(tmp_path, body)
    assert result.returncode != 0 and "reload" in result.stderr


def test_searxng_signals_during_the_rollback_itself_cannot_lose_the_restored_container(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    for name, kwargs, code in (
            ("hup-in-start", dict(curl_ok="old", sig_on="start", sigs="HUP"), 1),   # the health check fails by itself
            ("int-then-term-in-start", dict(curl_ok="old", sig_on="start", sigs="INT TERM"), 1),
            ("signal-then-signal", dict(curl_ok="none", interrupt="INT", sig_on="start", sigs="TERM"), 130)):
        sub = tmp_path / name
        sub.mkdir()
        result, containers, settings, prev = drive(sub, body, **kwargs)
        assert result.returncode == code, (name, result.returncode, result.stderr)
        assert containers == {"sisyphos-searxng": ("running", "old")}, name
        assert settings == old.replace("\\n", "\n") and not prev, name


def test_searxng_a_signal_while_the_old_container_is_being_stopped_puts_it_back(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    for signal, code in (("INT", 130), ("TERM", 143), ("HUP", 129)):
        sub = tmp_path / signal
        sub.mkdir()
        result, containers, settings, prev = drive(sub, body, curl_ok="new", sig_on="stop", sigs=signal)
        assert result.returncode == code, (signal, result.returncode, result.stderr)
        assert containers == {"sisyphos-searxng": ("running", "old")}, signal
        assert settings == old.replace("\\n", "\n") and not prev


def test_searxng_a_hangup_during_the_health_check_exits_129_with_the_old_container_back(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="none", interrupt="HUP")
    assert result.returncode == 129 and containers == {"sisyphos-searxng": ("running", "old")}


# ---- install-panel.sh: every LLAMA_ADMIN_ line stays, and the probe asks for something the panel answers itself ----

UNIT_INSTALLED = ('[Service]\\nEnvironment="LLAMA_ADMIN_PANEL_HOSTS=10.10.10.10,my-real-host"\\n'
                  'Environment="LLAMA_ADMIN_LAN_NETWORKS=192.168.5.0/24"\\n'
                  'Environment="LLAMA_ADMIN_ALLOWED_ORIGINS=http://lab.example:3000"\\nExecStart=old\\n\\n[Install]\\nWantedBy=multi-user.target\\n')
UNIT_COMMITTED = ('[Service]\\nEnvironment="LLAMA_ADMIN_PANEL_HOSTS=10.10.10.10,placeholder"\\n'
                  'Environment="LLAMA_ADMIN_LAN_NETWORKS=10.10.10.0/24"\\nEnvironment="PYTHONDONTWRITEBYTECODE=1"\\n'
                  'ExecStart=new\\n\\n[Install]\\nWantedBy=multi-user.target\\n')


def test_a_panel_update_keeps_every_installed_llama_admin_line_including_ones_the_commit_lacks(tmp_path):
    body = (f"setup; printf '{UNIT_INSTALLED}' > \"$UNIT\"; printf '{UNIT_COMMITTED}' > \"$T/new/llama-swap-admin.service\"\n"
            'update_panel "$T/new"').replace("\\\\n", "\\n")
    result, root = panel(tmp_path, body)
    assert result.returncode == 0, result.stderr
    text = (root / "llama-swap-admin.service").read_text()
    assert text.count('LLAMA_ADMIN_PANEL_HOSTS=10.10.10.10,my-real-host"') == 1 and "placeholder" not in text
    assert text.count("LLAMA_ADMIN_LAN_NETWORKS=") == 1 and "192.168.5.0/24" in text and "10.10.10.0/24" not in text
    assert text.count('LLAMA_ADMIN_ALLOWED_ORIGINS=http://lab.example:3000"') == 1
    assert text.index("ALLOWED_ORIGINS") < text.index("[Install]") and "PYTHONDONTWRITEBYTECODE=1" in text
    assert "[Install]" in text.splitlines()  # on a line of its own: glued to the line before, systemd loses the section
    assert "ExecStart=new" in text


def test_a_good_update_is_not_rolled_back_because_llama_swap_is_down(tmp_path):
    result, root = panel(tmp_path, 'setup; touch "$T/llama-down"; update_panel "$T/new"')
    assert result.returncode == 0, result.stderr
    assert (root / "opt" / "app.py").read_text() == 'x = "good-new"\n'
    assert "/api/status" not in PANEL_SCRIPT.read_text().split("PROBE_URL=")[1].split("\n")[0]


def test_the_new_panel_must_answer_like_the_old_one_did_before_the_update(tmp_path):
    body = 'setup; set_traps; echo \'x = "good-new-answers500"\' > "$T/new/admin/app.py"; update_panel "$T/new"'
    result, root = panel(tmp_path, body)  # the old panel answered 200, the new one answers 500: rolled back
    assert result.returncode != 0 and (root / "opt" / "app.py").read_text() == 'x = "good-old"\n'
    sub = tmp_path / "both"
    body = ('setup; echo \'x = "answers500-old"\' > "$PANEL/app.py"; echo \'x = "answers500-old"\' > "$T/running"\n'
            'echo \'x = "good-new-answers500"\' > "$T/new/admin/app.py"; update_panel "$T/new"')
    result, root = panel(sub, body)  # the old panel already answered 500 on that path: the new one may, too
    assert result.returncode == 0, result.stderr


def test_searxng_a_failed_pull_changes_nothing_on_disk(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="old", pull_fail=True)
    assert result.returncode != 0
    assert containers == {"sisyphos-searxng": ("running", "old")}
    assert settings == old.replace("\\n", "\n") and not prev
    assert not list((tmp_path / "conf").glob("settings.yml.*"))  # no staged file left behind


def test_searxng_a_shell_error_after_the_cutover_began_puts_the_settings_back(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="old", rename_fail=True)
    assert result.returncode != 0
    assert containers == {"sisyphos-searxng": ("running", "old")}  # the rename failed: the old one was never touched
    assert settings == old.replace("\\n", "\n") and not prev


def test_searxng_the_new_settings_are_staged_beside_the_live_ones_until_the_pull_is_done(tmp_path):
    script = SEARXNG.read_text()
    main = script[script.index("main() {"):]
    assert main.index("docker pull") < main.index('mv -f "$DIR/settings.yml.stage" "$DIR/settings.yml"')


def test_searxng_a_second_install_at_the_same_time_is_refused_before_any_recovery(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = (seed(old, "sisyphos-searxng:running:cur", "sisyphos-searxng-prev:stopped:old")
            + 'exec 8>"$LOCK"; flock -n 8\nrun_main')
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="all")
    assert result.returncode != 0 and "another install is running" in result.stderr
    assert containers == {"sisyphos-searxng": ("running", "cur"), "sisyphos-searxng-prev": ("stopped", "old")}


def test_searxng_a_restored_container_that_does_not_answer_is_reported_as_such(tmp_path):
    old = OLD_SETTINGS % SECRET_A
    body = seed(old, "sisyphos-searxng:running:old") + "run_main"
    result, containers, settings, prev = drive(tmp_path, body, curl_ok="none")
    assert result.returncode != 0 and "rolled back" in result.stderr and "DOES NOT ANSWER" in result.stderr
    sub = tmp_path / "ok"
    sub.mkdir()
    result, *_ = drive(sub, body, curl_ok="old")
    assert "DOES NOT ANSWER" not in result.stderr and "answers again" in result.stderr


def test_a_release_that_answers_500_does_not_pass_the_probe_and_is_not_marked_good(tmp_path):
    body = 'setup; echo active > "$T/gw-state"; touch "$T/gw-500"; switch_release "$SHA_NEW"'
    result, root = gateway(tmp_path, body)
    assert result.returncode != 0 and "does not answer" in result.stderr
    assert not (root / "opt" / "releases" / SHA_NEW / ".good").exists()


def test_the_probe_before_the_stop_is_as_strict_as_the_probe_after_the_start(tmp_path):
    # the release being replaced answers 500: it is not known to have worked, so the older bundle stays
    body = ('setup; echo active > "$T/gw-state"; touch "$T/gw-500"; mkdir -p "$PREFIX/rollback"\n'
            'echo releases/older > "$PREFIX/rollback/release"\n( switch_release "$SHA_NEW" ) || true')
    result, root = gateway(tmp_path, body)
    assert (root / "opt" / "rollback" / "release").read_text() == "releases/older\n"
    assert "not known to have worked" in result.stderr


# ---- --rollback must not authorize a phone that was revoked after the snapshot ----

DEVICE_COLUMNS = ("id", "name", "cert_sha256", "serial", "created_at", "last_seen_at", "revoked_at")


def make_db(path: Path, schema: int, devices=(), extra_column: bool = False, other_row: bool = False) -> Path:
    """A real gateway database: created by this branch's store (schema 2); schema 1 is what the live server has."""
    from sisyphos_gateway.store import Store

    path.parent.mkdir(parents=True, exist_ok=True)
    Store(path).close()
    conn = sqlite3.connect(path)
    if schema == 1:
        conn.execute("DROP TABLE tool_proposals")
        conn.execute("PRAGMA user_version = 1")
    if extra_column:
        conn.execute("ALTER TABLE devices ADD COLUMN push_token TEXT")
    for device in devices:
        conn.execute(f"INSERT INTO devices ({', '.join(DEVICE_COLUMNS)}) VALUES (?,?,?,?,?,?,?)", device)
    if other_row:
        conn.execute("INSERT INTO conversations (id, title, created_at, updated_at) VALUES ('c1','keep','t','t')")
    conn.commit()
    conn.close()
    return path


def dev(name: str, fp: str, revoked: str | None = None, created: str = "2026-12-01T00:00:00Z"):
    return (f"id-{fp}", name, fp, "1", created, None, revoked)


def devices_of(path: Path) -> dict:
    conn = sqlite3.connect(path)
    rows = conn.execute("SELECT cert_sha256, name, revoked_at FROM devices").fetchall()
    conn.close()
    return {fp: (name, revoked) for fp, name, revoked in rows}


def reconcile(tmp_path: Path, current: Path, restored: Path):
    return gateway(tmp_path, f"reconcile_devices {shlex.quote(str(current))} {shlex.quote(str(restored))}",
                   REAL_RECONCILE="1")


def test_reconcile_carries_a_revocation_made_after_the_snapshot_into_the_restored_database(tmp_path):
    restored = make_db(tmp_path / "r.sqlite", 1, [dev("telefon", "aa"), dev("tablet", "bb")], other_row=True)
    current = make_db(tmp_path / "c.sqlite", 2, [dev("telefon", "aa", revoked="2026-12-10T00:00:00Z"), dev("tablet", "bb")])
    result, _ = reconcile(tmp_path, current, restored)
    assert result.returncode == 0, result.stderr
    assert devices_of(restored) == {"aa": ("telefon", "2026-12-10T00:00:00Z"), "bb": ("tablet", None)}
    conn = sqlite3.connect(restored)  # only the devices table was touched, the schema version stays
    assert conn.execute("PRAGMA user_version").fetchone()[0] == 1
    assert conn.execute("SELECT title FROM conversations").fetchall() == [("keep",)]


def test_reconcile_keeps_a_phone_paired_after_the_snapshot_working(tmp_path):
    restored = make_db(tmp_path / "r.sqlite", 1, [dev("telefon", "aa")])
    current = make_db(tmp_path / "c.sqlite", 2, [dev("telefon", "aa"), dev("yeni", "cc")])
    result, _ = reconcile(tmp_path, current, restored)
    assert result.returncode == 0, result.stderr
    assert devices_of(restored) == {"aa": ("telefon", None), "cc": ("yeni", None)}


def test_reconcile_handles_a_phone_revoked_and_paired_again_under_the_same_name(tmp_path):
    restored = make_db(tmp_path / "r.sqlite", 1, [dev("telefon", "aa")])
    current = make_db(tmp_path / "c.sqlite", 2, [dev("telefon", "aa", revoked="2026-12-10T00:00:00Z"),
                                                 dev("telefon", "dd")])
    result, _ = reconcile(tmp_path, current, restored)
    assert result.returncode == 0, result.stderr
    assert devices_of(restored) == {"aa": ("telefon", "2026-12-10T00:00:00Z"), "dd": ("telefon", None)}


def test_reconcile_uses_only_the_columns_both_schemas_have(tmp_path):
    restored = make_db(tmp_path / "r.sqlite", 1, [dev("telefon", "aa")])
    current = make_db(tmp_path / "c.sqlite", 2, [dev("telefon", "aa", revoked="x"), dev("yeni", "cc")], extra_column=True)
    result, _ = reconcile(tmp_path, current, restored)
    assert result.returncode == 0, result.stderr
    assert devices_of(restored)["aa"][1] == "x" and "cc" in devices_of(restored)


def test_reconcile_refuses_an_unreadable_current_database_and_leaves_the_restored_one_alone(tmp_path):
    restored = make_db(tmp_path / "r.sqlite", 1, [dev("telefon", "aa")])
    current = tmp_path / "c.sqlite"
    current.write_bytes(b"this is not a database" * 100)
    result, _ = reconcile(tmp_path, current, restored)
    assert result.returncode != 0
    assert devices_of(restored) == {"aa": ("telefon", None)}


def test_reconcile_runs_as_the_service_user_with_an_isolated_system_python():
    script = SCRIPT.read_text()
    block = script[script.index("reconcile_devices() {"):script.index("switch_release() {")]
    assert "as_service /usr/bin/python3 -I -c" in block and "checkout" not in block.replace("never code from the checkout", "")
    assert script.count("runuser -u sisyphos --") == 1


def rollback_tree(tmp_path: Path, current_devices, restored_devices, current_bytes: bytes | None = None):
    """The bundle's snapshot and the live database as real files; returns the shell body that rolls back."""
    root = tmp_path / "t"
    bundle = root / "opt" / "rollback"
    bundle.mkdir(parents=True)
    (bundle / "release").write_text(f"releases/{SHA_OLD}\n")
    (bundle / "database").write_text("present\n")
    make_db(bundle / "gateway.sqlite", 1, restored_devices)
    live = root / "state" / "gateway.sqlite"
    if current_bytes is None:
        make_db(live, 2, current_devices)
    else:
        live.parent.mkdir(parents=True)
        live.write_bytes(current_bytes)
    return ('setup; touch "$T/no-flush"; ln -sfn "releases/$SHA_NEW" "$PREFIX/current"; '
            'echo active > "$T/gw-state"; rollback_release')


def test_rollback_does_not_authorize_a_phone_revoked_since_the_upgrade(tmp_path):
    body = rollback_tree(tmp_path, [dev("telefon", "aa", revoked="2026-12-10T00:00:00Z"), dev("yeni", "cc")],
                         [dev("telefon", "aa")])
    result, root = gateway(tmp_path, body, stdin="yes\n", REAL_RECONCILE="1")
    assert result.returncode == 0, result.stderr
    assert devices_of(root / "state" / "gateway.sqlite") == {"aa": ("telefon", "2026-12-10T00:00:00Z"), "cc": ("yeni", None)}
    assert "systemctl restart sisyphos-gateway" in calls(root)


def test_rollback_with_an_unreadable_current_database_lists_the_phones_and_asks_again(tmp_path):
    body = rollback_tree(tmp_path, None, [dev("telefon", "aa"), dev("tablet", "bb", revoked="old")],
                         current_bytes=b"broken" * 200)
    result, root = gateway(tmp_path, body, stdin="yes\nno\n", REAL_RECONCILE="1")
    assert result.returncode != 0 and "nothing changed" in result.stderr
    assert "telefon" in result.stdout + result.stderr and "tablet" not in (result.stdout + result.stderr).split("authorize")[0]
    # Nothing changed: a boot later must not find the restored database, which authorizes a phone that may be revoked.
    assert (root / "state" / "gateway.sqlite").read_bytes() == b"broken" * 200
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"
    assert [p.name for p in (root / "state").iterdir()] == ["gateway.sqlite"]
    assert not (root / "opt" / "rolled-back").exists()
    sub = tmp_path / "second"
    body = rollback_tree(sub, None, [dev("telefon", "aa")], current_bytes=b"broken" * 200)
    result, root = gateway(sub, body, stdin="yes\nauthorize\n", REAL_RECONCILE="1")
    assert result.returncode == 0, result.stderr
    assert "systemctl restart sisyphos-gateway" in calls(root)
    assert devices_of(root / "state" / "gateway.sqlite") == {"aa": ("telefon", None)}


def test_rollback_without_a_current_database_asks_too(tmp_path):
    """Nothing to compare with means nothing is known about revocations since the upgrade."""
    body = rollback_tree(tmp_path, [], [dev("telefon", "aa")]).replace("setup;", 'setup; rm "$STATE/gateway.sqlite";', 1)
    result, root = gateway(tmp_path, body, stdin="yes\nno\n", REAL_RECONCILE="1")
    assert result.returncode != 0 and "no current database" in result.stderr and "telefon" in result.stderr
    assert not (root / "state" / "gateway.sqlite").exists()
    assert os.readlink(root / "opt" / "current") == f"releases/{SHA_NEW}"


def test_a_searxng_install_that_loses_the_lock_leaves_the_winners_staged_settings(tmp_path):
    body = ('mkdir -p "$DIR"; echo winner > "$DIR/settings.yml.stage"\nexec 8>"$LOCK"; flock -n 8\nrun_main')
    drive(tmp_path, body)
    staged = next(tmp_path.rglob("settings.yml.stage"), None)
    assert staged is not None and staged.read_text() == "winner\n"


OLDER = "c" * 40
LEFTOVERS = f'''setup; echo active > "$T/gw-state"
mkdir -p "$PREFIX/releases/{OLDER}/bin" "$PREFIX/releases/not-a-release"; touch "$PREFIX/releases/{OLDER}/.good"
'''


def releases(root: Path) -> set[str]:
    return {path.name for path in (root / "opt/releases").iterdir()}


def test_a_release_that_works_leaves_only_itself_and_the_way_back(tmp_path):
    result, root = gateway(tmp_path, LEFTOVERS + 'switch_release "$SHA_NEW"')
    assert result.returncode == 0, result.stderr
    assert releases(root) == {SHA_OLD, SHA_NEW, "not-a-release"}  # it only ever removes what it made


def test_the_way_back_stays_also_when_it_is_older_than_the_release_before(tmp_path):
    """C is installed over a B that never worked: the bundle goes back to A, so A must still be there."""
    body = LEFTOVERS + f'''switch_release "$SHA_NEW" > /dev/null; rm "$PREFIX/releases/$SHA_NEW/.good"; touch "$T/gw-500"
mkdir -p "$PREFIX/releases/{OLDER}"; touch "$PREFIX/releases/{OLDER}/.complete"
for name in host.env capabilities.yaml edge/nginx.conf; do echo new > "$ETC/$name.new"; done
PROBES=0; gateway_answers() {{ ((++PROBES > 1)); }}
switch_release {OLDER}'''
    result, root = gateway(tmp_path, body)
    assert result.returncode == 0, result.stderr
    assert (root / "opt/rollback/release").read_text().strip() == f"releases/{SHA_OLD}"
    assert releases(root) == {SHA_OLD, OLDER, "not-a-release"}


@pytest.mark.parametrize("trouble", ['touch "$T/gw-dead"', 'echo inactive > "$T/gw-state"'])
def test_nothing_is_removed_while_the_new_release_is_not_known_to_work(tmp_path, trouble):
    _, root = gateway(tmp_path, LEFTOVERS + trouble + '; (switch_release "$SHA_NEW")')
    assert releases(root) == {SHA_OLD, SHA_NEW, OLDER, "not-a-release"}
