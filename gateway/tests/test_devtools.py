from urllib.parse import unquote

from sisyphos_gateway.auth import fingerprint_from_header
from sisyphos_gateway.devtools import main
from sisyphos_gateway.store import Store


def test_dev_device_is_registered(tmp_path, capsys):
    assert main([str(tmp_path), "laptop"]) == 0
    header = (tmp_path / "dev-laptop.header").read_text()
    assert unquote(header).startswith("-----BEGIN CERTIFICATE-----")
    device = Store(tmp_path / "gateway.sqlite").device_by_fingerprint(fingerprint_from_header(header))
    assert device["name"] == "laptop"
    assert "X-Client-Verify: SUCCESS" in capsys.readouterr().out
