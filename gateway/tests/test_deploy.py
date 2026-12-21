import os
import re
import shlex
import subprocess
from pathlib import Path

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
    assert script.rstrip().splitlines()[-1] == 'main "$@"; exit $?'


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
    switch = script.index('step "Switch')
    assert script.index("nginx -t") < switch
    assert script.index("sisyphos_gateway.pair init") < switch
    assert script.index("nginx.conf.new") < script.index("nginx -t")
    assert script.index('mv -T "$PREFIX/current.new"') > switch


def test_the_export_is_checked_and_secrets_are_written_private():
    script = SCRIPT.read_text()
    assert 'find "$SRC" ! -type f ! -type d' in script and "contains links or special files" in script
    assert script.index('find "$SRC" ! -type f ! -type d') > script.index("tar -x")
    assert re.search(r"\(umask 077;[^\n]*host\.env\.new", script)


def test_the_rollback_bundle_is_replaced_only_when_switching_releases():
    script = SCRIPT.read_text()
    guard = 'if [[ -n $previous && $previous != "releases/$sha" ]]; then'
    assert script.count(guard) == 1
    start = script.index(guard)
    block = script[start:script.index("\n    fi\n", start)]
    assert start > script.index('step "Switch')
    assert "rollback.new" in block and 'mv -T "$PREFIX/rollback.new" "$PREFIX/rollback"' in block
    assert script.count("rollback.new") == block.count("rollback.new")
    assert ".prev" not in script and "previous symlink" not in script
    assert not re.search(r"ln -s\S* [^\n]*\bprevious\b", script)


def test_the_logrotate_file_is_installed():
    assert "/etc/logrotate.d/sisyphos-edge" in SCRIPT.read_text()
    assert (ROOT / "deploy" / "logrotate" / "sisyphos-edge").is_file()


def test_the_install_script_never_does_the_cutover():
    script = SCRIPT.read_text()
    for forbidden in ("ufw ", "docker ", "systemctl enable", "systemctl start"):
        assert forbidden not in script


def test_the_scripts_are_valid_bash_and_executable():
    for path in (SCRIPT, SEARXNG, ROOT / "deploy" / "make-lock.sh"):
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
    assert "umask 077" in write and write.index("umask 077") < write.index("settings.yml.new")
    assert 'chown "root:$SEARXNG_ID"' in write and "chmod 0640" in write
    assert write.index("chmod 0640") < write.index("mv -f")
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
    assert backup < script.index('write_settings "$secret"')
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
DIR="$FAKE_DIR"; HEALTH_SECONDS=1; HEALTH_SLEEP=0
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
    pull|logs) return 0 ;;
    inspect)
        local fmt=""; if [[ $1 == --format ]]; then fmt=$2; shift 2; fi
        [[ -d $S/c/$1 ]] || return 1
        case $fmt in
        "") ;;
        *State.Running*) [[ $(<"$S/c/$1/state") == running ]] && echo true || echo false ;;
        *sisyphos.want*) cat "$S/c/$1/want" ;;
        *) echo "fake docker: unknown template $fmt" >&2; return 99 ;;
        esac ;;
    rename) [[ -d $S/c/$1 && ! -e $S/c/$2 ]] || return 1; mv "$S/c/$1" "$S/c/$2" ;;
    stop) [[ -d $S/c/$1 ]] || return 1; echo stopped > "$S/c/$1/state" ;;
    start) [[ -d $S/c/$1 ]] || return 1; echo running > "$S/c/$1/state" ;;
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
run_main() { set +e; (set -e; main); local rc=$?; set -e; return $rc; }
'''

OLD_SETTINGS = 'old settings\nserver:\n  secret_key: "%s"\n'
SECRET_A = "a" * 64
SECRET_B = "b" * 64


def drive(tmp_path: Path, body: str, curl_ok: str = "all", run_fail: bool = False):
    """Source the real script, define the fakes, run `body`; returns (result, containers, settings, prev exists)."""
    state, conf = tmp_path / "state", tmp_path / "conf"
    conf.mkdir()
    env = {**os.environ, "FAKE_STATE": str(state), "FAKE_DIR": str(conf), "CURL_OK": curl_ok,
           "RUN_FAIL": "1" if run_fail else "0"}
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
