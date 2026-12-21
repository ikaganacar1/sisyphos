from pathlib import Path

from sisyphos_gateway.config import PROJECT_ROOT, Settings
from sisyphos_gateway.main import uvicorn_options


def test_a_unix_socket_when_sisyphos_uds_is_set():
    options = uvicorn_options({"SISYPHOS_UDS": "/run/sisyphos-gateway/gateway.sock"})
    assert options["uds"] == "/run/sisyphos-gateway/gateway.sock"
    assert "host" not in options and "port" not in options


def test_loopback_tcp_by_default():
    options = uvicorn_options({})
    assert (options["host"], options["port"]) == ("127.0.0.1", 11450)
    assert uvicorn_options({"SISYPHOS_PORT": "11460"})["port"] == 11460


def test_forwarded_headers_are_never_trusted():
    assert uvicorn_options({})["proxy_headers"] is False
    assert uvicorn_options({"SISYPHOS_UDS": "/tmp/s"})["proxy_headers"] is False


def test_the_capabilities_file_can_be_moved(monkeypatch, tmp_path):
    monkeypatch.delenv("SISYPHOS_CAPABILITIES", raising=False)
    assert Settings.from_env().capabilities_file == PROJECT_ROOT / "capabilities.yaml"
    monkeypatch.setenv("SISYPHOS_CAPABILITIES", str(tmp_path / "caps.yaml"))
    assert Settings.from_env().capabilities_file == tmp_path / "caps.yaml"
