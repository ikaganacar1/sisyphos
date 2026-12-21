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


def test_bad_name_is_rejected(tmp_path, capsys):
    for name in ("Laptop", "-x", "a b", "../x", "x" * 33, ""):
        assert main([str(tmp_path), name]) == 2
    assert not list(tmp_path.iterdir())
    assert "Invalid device name" in capsys.readouterr().err


def test_header_file_is_private(tmp_path):
    (tmp_path / "dev-laptop.header").write_text("old")
    (tmp_path / "dev-laptop.header").chmod(0o644)
    assert main([str(tmp_path), "laptop"]) == 0
    assert (tmp_path / "dev-laptop.header").stat().st_mode & 0o777 == 0o600


def test_production_state_dir_is_refused(monkeypatch, tmp_path, capsys):
    from sisyphos_gateway import devtools
    monkeypatch.setattr(devtools, "PRODUCTION_STATE_DIR", tmp_path)
    assert main([str(tmp_path), "laptop"]) == 2
    assert "production" in capsys.readouterr().err
    assert not list(tmp_path.iterdir())
    assert main([str(tmp_path), "laptop", "--allow-production"]) == 0
    assert "until it is revoked" in capsys.readouterr().out
