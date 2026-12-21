import os
import re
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
    assert "keep_only: [duckduckgo, bing]" in script and "- name: bing\n    disabled: false" in script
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
    assert script.rstrip().splitlines()[-1] == 'main "$@"; exit $?'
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
    assert "deadline=$((SECONDS + 60))" in wait and "--connect-timeout 2" in wait and "--max-time" in wait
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
