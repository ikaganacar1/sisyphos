import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "deploy" / "install-gateway.sh"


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


def test_the_edge_unit_and_the_install_script_agree():
    script = SCRIPT.read_text()
    edge = unit("sisyphos-edge.service")
    assert all("/etc/sisyphos/edge/nginx.conf" in line for line in edge["ExecStart"] + edge["ExecStartPre"])
    assert edge["PIDFile"] == ["/run/sisyphos-edge/edge.pid"] and "RUN_DIR=/run/sisyphos-edge" in script
    assert "user www-data sisyphos;" in script  # workers join the gateway's group to open its socket (D2)
    assert "GATEWAY_SOCKET=/run/sisyphos-gateway/gateway.sock" in script


def test_the_install_script_treats_host_env_as_data_and_installs_only_committed_code():
    script = SCRIPT.read_text()
    assert not re.search(r"(?m)^\s*(source|\.)\s", script)  # host.env is never executed
    assert "read_ip PUBLIC_IP" in script and "read_ip LAN_IP" in script
    assert "git -C \"$REPO\" -c safe.directory=\"$REPO\" archive" in script
    assert "status --porcelain -- gateway deploy" in script
    assert "--no-build-isolation" in script and "pip\" check" in script


def test_the_install_script_never_does_the_cutover():
    script = SCRIPT.read_text()
    for forbidden in ("ufw ", "docker ", "systemctl enable", "systemctl start"):
        assert forbidden not in script


def test_the_install_script_is_valid_bash():
    subprocess.run(["bash", "-n", str(SCRIPT)], check=True)


def test_the_host_env_example_uses_a_documentation_address():
    text = (ROOT / "deploy" / "host.env.example").read_text()
    assert "PUBLIC_IP=203.0.113.10" in text and "LAN_IP=10.10.10.10" in text


def test_the_lock_pins_every_runtime_dependency_and_the_build_backend():
    lock = (ROOT / "gateway" / "requirements.lock").read_text().replace("_", "-")
    for name in ("fastapi", "uvicorn", "httpx", "cryptography", "segno", "pillow", "pypdf", "pyyaml",
                 "python-multipart", "websockets", "setuptools"):
        assert re.search(rf"(?im)^{re.escape(name)}==", lock), name
    assert not re.search(r"(?im)^(pytest|pip|sisyphos-gateway)\b", lock)
