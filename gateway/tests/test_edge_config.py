import re
import shutil
import subprocess
from pathlib import Path

import pytest

from sisyphos_gateway import edge, pki

TEMPLATE = Path(__file__).resolve().parents[2] / "deploy" / "edge" / "nginx.conf.template"
NGINX = shutil.which("nginx") or ("/usr/sbin/nginx" if Path("/usr/sbin/nginx").exists() else None)


def values(tmp_path, paths, socket_path):
    for name in ("run", "log"):
        (tmp_path / name).mkdir(exist_ok=True)
    return {"USER_LINE": "", "RUN_DIR": str(tmp_path / "run"), "LOG_DIR": str(tmp_path / "log"),
            "LISTEN": "127.0.0.1:28444", "GATEWAY_SOCKET": str(socket_path),
            "SERVER_CHAIN": str(paths.server_chain), "SERVER_KEY": str(paths.server_key),
            "DEVICE_CA": str(paths.ca_cert)}


def test_render_fills_every_placeholder_and_refuses_gaps():
    assert edge.render("a @X@ b", {"X": "1"}) == "a 1 b"
    with pytest.raises(ValueError, match="@Y@"):
        edge.render("@X@ @Y@", {"X": "1"})


def test_every_proxied_location_writes_both_identity_headers():
    text = TEMPLATE.read_text()
    locations = re.findall(r"location [^{]+\{(.*?)\n        \}", text, re.S)
    proxied = [body for body in locations if "proxy_pass" in body]
    assert len(proxied) == 3
    for body in proxied:
        assert "proxy_set_header X-Client-Verify $ssl_client_verify;" in body
        assert "proxy_set_header X-Client-Cert $ssl_client_escaped_cert;" in body
    assert "ssl_verify_client on;" in text and "ssl_protocols TLSv1.3;" in text
    assert "underscores_in_headers on" not in text
    events = next(body for body in locations if "$connection_upgrade" in body)
    assert "limit_conn perip 8;" in events and "limit_req zone=ws" in events
    assert "client_header_timeout 10s;" in text


def test_json_errors_worker_count_and_server_connection_cap():
    text = TEMPLATE.read_text()
    assert "worker_processes 2;" in text
    assert re.search(r"(?m)^        limit_conn perip 50;$", text)
    for line in ("error_page 404 = @not_found;", "error_page 413 = @too_large;", "error_page 429 = @rate_limited;",
                 "error_page 502 503 504 = @gateway_down;"):
        assert line in text
    expected = {"not_found": ("404", "not_found"), "too_large": ("413", "too_large"),
                "rate_limited": ("429", "http_error"), "gateway_down": ("502", "http_error")}
    for name, (status, code) in expected.items():
        body = re.search(rf"location @{name} \{{(.*?)\n        \}}", text, re.S).group(1)
        assert "default_type application/json;" in body
        assert f"return {status} '{{\"error\":{{\"code\":\"{code}\",\"message\":" in body
    assert "proxy_intercept_errors" not in text


@pytest.mark.skipif(NGINX is None, reason="nginx is not installed")
def test_the_rendered_config_passes_nginx_t(tmp_path):
    paths = pki.PkiPaths(tmp_path / "pki")
    pki.init_pki(paths, ["127.0.0.1"])
    conf = tmp_path / "nginx.conf"
    conf.write_text(edge.render(TEMPLATE.read_text(), values(tmp_path, paths, tmp_path / "run" / "g.sock")))
    result = subprocess.run([NGINX, "-t", "-q", "-e", str(tmp_path / "log" / "error.log"), "-p", str(tmp_path),
                             "-c", str(conf)], capture_output=True, text=True)
    assert result.returncode == 0, result.stderr


def test_the_logrotate_file_caps_the_log_size_and_says_how_often_it_runs():
    text = (TEMPLATE.parents[1] / "logrotate" / "sisyphos-edge").read_text()
    assert re.search(r"(?m)^\s*maxsize 50M$", text) and "once a day" in text
