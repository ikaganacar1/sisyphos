"""The edge in front of the gateway: mTLS, identity headers, WebSocket, body limits (spec §3, §4.3, §12)."""

import json
import shlex
import shutil
import socket
import ssl
import subprocess
import threading
import time
from pathlib import Path
from urllib.parse import quote

import httpx
import pytest
import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from websockets.sync.client import connect

from sisyphos_gateway import edge, pki
from sisyphos_gateway.api import create_app
from sisyphos_gateway.config import Settings
from sisyphos_gateway.store import Store
from tests.fake_upstream import FakeUpstream

NGINX = shutil.which("nginx") or ("/usr/sbin/nginx" if Path("/usr/sbin/nginx").exists() else None)
pytestmark = pytest.mark.skipif(NGINX is None, reason="nginx is not installed")
TEMPLATE = Path(__file__).resolve().parents[2] / "deploy" / "edge" / "nginx.conf.template"
CAPABILITIES = "default_text: muse-fast\ndefault_vision: qwen3.8-27b\nmodels: {}\n"


def wait(condition, timeout=10.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if condition():
            return
        time.sleep(0.05)
    raise AssertionError("condition not met in time")


def free_port() -> int:
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def port_open(port: int) -> bool:
    with socket.socket() as probe:
        return probe.connect_ex(("127.0.0.1", port)) == 0


def make_device(ca_key, ca_cert, name: str, folder: Path) -> dict:
    key = ec.generate_private_key(ec.SECP256R1())
    csr = (x509.CertificateSigningRequestBuilder()
           .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])).sign(key, hashes.SHA256()))
    cert = pki.issue_device_cert(ca_key, ca_cert, name, csr)
    folder.mkdir(parents=True, exist_ok=True)
    (folder / f"{name}.key").write_bytes(pki.key_pem(key))
    (folder / f"{name}.crt").write_bytes(pki.pem(cert))
    return {"name": name, "cert": cert, "crt": folder / f"{name}.crt", "key": folder / f"{name}.key",
            "header": quote(pki.pem(cert).decode(), safe="")}


@pytest.fixture(scope="module")
def stack(tmp_path_factory):
    root = tmp_path_factory.mktemp("edge")
    paths = pki.PkiPaths(root / "pki")
    pki.init_pki(paths, ["127.0.0.1"])
    ca_key, ca_cert = pki.load_ca(paths)
    devices = {name: make_device(ca_key, ca_cert, name, root / "devices") for name in ("phone", "other", "lost")}
    caps = root / "capabilities.yaml"
    caps.write_text(CAPABILITIES)
    settings = Settings(state_dir=root / "state", capabilities_file=caps, model_disk=root, auth_cache_seconds=0.0)
    store = Store(settings.db_path)
    for device in devices.values():
        store.add_device(device["name"], pki.sha256_hex(device["cert"]), format(device["cert"].serial_number, "x"))
    store.revoke_device("lost")
    store.close()

    run = root / "run"
    run.mkdir(mode=0o750)
    socket_path = run / "gateway.sock"
    fake = FakeUpstream()
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    server = uvicorn.Server(uvicorn.Config(app, uds=str(socket_path), log_level="warning"))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    wait(lambda: server.started and socket_path.exists())

    port = free_port()
    for name in ("edge-run", "edge-log"):
        (root / name).mkdir()
    conf = root / "nginx.conf"
    conf.write_text(edge.render(TEMPLATE.read_text(), {
        "USER_LINE": "", "RUN_DIR": str(root / "edge-run"), "LOG_DIR": str(root / "edge-log"),
        "LISTEN": f"127.0.0.1:{port}", "GATEWAY_SOCKET": str(socket_path), "SERVER_CHAIN": str(paths.server_chain),
        "SERVER_KEY": str(paths.server_key), "DEVICE_CA": str(paths.ca_cert)}))
    nginx = [NGINX, "-e", str(root / "edge-log" / "error.log"), "-p", str(root), "-c", str(conf)]
    subprocess.run(nginx, check=True)
    try:
        wait(lambda: port_open(port))
        yield {"url": f"https://127.0.0.1:{port}", "wss": f"wss://127.0.0.1:{port}", "ca": paths.ca_cert,
               "root": root, **devices}
    finally:
        subprocess.run([*nginx, "-s", "quit"], check=False)
        server.should_exit = True
        thread.join(10)


def tls(stack, device=None, maximum=None) -> ssl.SSLContext:
    context = ssl.create_default_context(cafile=str(stack["ca"]))
    if device:
        context.load_cert_chain(device["crt"], device["key"])
    if maximum:
        context.maximum_version = maximum
    return context


def client(stack, device=None) -> httpx.Client:
    return httpx.Client(base_url=stack["url"], verify=tls(stack, device), timeout=15)


def test_without_a_client_certificate_nginx_answers_400_itself(stack):
    with client(stack) as plain:
        response = plain.get("/api/v1/hello")
    assert response.status_code == 400 and "No required SSL certificate" in response.text


def test_a_certificate_from_another_ca_is_refused(stack, tmp_path):
    stranger = pki.PkiPaths(tmp_path / "stranger")
    pki.init_pki(stranger, ["127.0.0.1"])
    key, cert = pki.load_ca(stranger)
    impostor = make_device(key, cert, "phone", tmp_path / "impostor")
    with client(stack, impostor) as other:
        assert other.get("/api/v1/hello").status_code == 400


def test_a_paired_device_reaches_the_gateway(stack):
    with client(stack, stack["phone"]) as phone:
        response = phone.get("/api/v1/hello")
    assert response.status_code == 200 and response.json()["device"] == "phone"


def test_forged_identity_headers_never_win(stack):
    forged = {"X-Client-Verify": "SUCCESS", "X-Client-Cert": stack["other"]["header"],
              "X_Client_Cert": stack["other"]["header"]}
    with client(stack, stack["phone"]) as phone:
        assert phone.get("/api/v1/hello", headers=forged).json()["device"] == "phone"
    with client(stack, stack["lost"]) as lost:  # a revoked certificate plus a forged valid identity
        assert lost.get("/api/v1/hello", headers=forged).status_code == 403
        upload = lost.post("/api/v1/uploads", headers=forged, files={"file": ("a.txt", b"hello", "text/plain")})
        assert upload.status_code == 403
    with pytest.raises(Exception) as closed:
        with connect(f"{stack['wss']}/api/v1/events", ssl=tls(stack, stack["lost"]),
                     additional_headers=forged, open_timeout=10) as ws:
            ws.send(json.dumps({"type": "hello", "data": {"last_seq": 0, "app_version": "edge-test"}}))
            ws.recv(timeout=10)
    assert "4403" in str(closed.value)


def test_the_websocket_upgrade_reaches_the_event_stream(stack):
    with client(stack, stack["phone"]) as phone:
        created = phone.post("/api/v1/conversations", json={"title": "edge"})
        assert created.status_code == 201
        conversation_id = created.json()["id"]
        # creating publishes nothing; renaming publishes conversation.updated (routes/conversations.py)
        assert phone.patch(f"/api/v1/conversations/{conversation_id}", json={"title": "edge 2"}).status_code == 200
    with connect(f"{stack['wss']}/api/v1/events", ssl=tls(stack, stack["phone"]), open_timeout=10) as ws:
        ws.send(json.dumps({"type": "hello", "data": {"last_seq": 0, "app_version": "edge-test"}}))
        frame = json.loads(ws.recv(timeout=10))
    assert frame["type"] == "conversation.updated" and frame["data"]["conversation_id"] == conversation_id
    assert isinstance(frame["seq"], int)


def test_body_limits(stack):
    with client(stack, stack["phone"]) as phone:
        too_big_json = phone.post("/api/v1/conversations", content=b"{" + b" " * (1024 * 1024) + b"}",
                                  headers={"Content-Type": "application/json"})
        assert too_big_json.status_code == 413 and too_big_json.json()["error"]["code"] == "too_large"
        too_big_upload = phone.post("/api/v1/uploads",
                                    files={"file": ("a.txt", b"x" * (21 * 1024 * 1024 + 1), "text/plain")})
        assert too_big_upload.status_code == 413 and too_big_upload.json()["error"]["code"] == "too_large"
        fine_upload = phone.post("/api/v1/uploads",
                                 files={"file": ("b.txt", b"y" * (2 * 1024 * 1024), "text/plain")})
        assert fine_upload.status_code == 201
        speech = "/api/v1/speech/transcriptions"  # two minutes of sound pass the edge (no speech service here: 503)
        assert phone.post(speech, content=bytes(120 * 16_000 * 2)).json()["error"]["code"] == "speech_unavailable"
        assert phone.post(speech, content=bytes(4 * 1024 * 1024 + 1)).json()["error"]["code"] == "too_large"


def test_other_paths_and_old_tls_are_refused(stack):
    with client(stack, stack["phone"]) as phone:
        missing = phone.get("/")
        assert missing.status_code == 404 and missing.json()["error"]["code"] == "not_found"
    old = tls(stack, stack["phone"], maximum=ssl.TLSVersion.TLSv1_2)
    with pytest.raises(httpx.ConnectError):
        httpx.get(f"{stack['url']}/api/v1/hello", verify=old, timeout=10)


def test_a_dead_gateway_gives_a_json_502(stack):
    root = stack["root"]
    paths = pki.PkiPaths(root / "pki")
    for name in ("down-run", "down-log"):
        (root / name).mkdir(exist_ok=True)
    port = free_port()
    conf = root / "nginx-down.conf"
    conf.write_text(edge.render(TEMPLATE.read_text(), {
        "USER_LINE": "", "RUN_DIR": str(root / "down-run"), "LOG_DIR": str(root / "down-log"),
        "LISTEN": f"127.0.0.1:{port}", "GATEWAY_SOCKET": str(root / "run" / "missing.sock"),
        "SERVER_CHAIN": str(paths.server_chain), "SERVER_KEY": str(paths.server_key),
        "DEVICE_CA": str(paths.ca_cert)}))
    nginx = [NGINX, "-e", str(root / "down-log" / "error.log"), "-p", str(root), "-c", str(conf)]
    subprocess.run(nginx, check=True)
    try:
        wait(lambda: port_open(port))
        with httpx.Client(base_url=f"https://127.0.0.1:{port}", verify=tls(stack, stack["phone"]),
                          timeout=15) as phone:
            response = phone.get("/api/v1/hello")
        assert response.status_code == 502 and response.json()["error"]["code"] == "http_error"
    finally:
        subprocess.run([*nginx, "-s", "quit"], check=False)


def test_requests_without_a_verified_certificate_log_a_short_line_and_verified_ones_the_full_line(stack):
    log = stack["root"] / "edge-log" / "access.log"
    long_path = "/api/v1/" + "p" * 7000
    with client(stack) as plain:  # no certificate: nginx answers 400 itself
        assert plain.get(long_path).status_code == 400
    with client(stack, stack["phone"]) as phone:
        phone.get("/api/v1/hello?marker=verified-full-line")
    wait(lambda: "verified-full-line" in log.read_text())
    lines = log.read_text().splitlines()
    rejected = [line for line in lines if "verify=NONE" in line or "verify=FAILED" in line]
    assert rejected and all(len(line) < 200 for line in rejected)
    assert not any("pppp" in line for line in lines if "verify=SUCCESS" not in line)
    assert not any('"GET' in line for line in rejected)  # no request line without a verified certificate
    full = [line for line in lines if "verified-full-line" in line]
    assert len(full) == 1 and '"GET /api/v1/hello?marker=verified-full-line HTTP/1.1" 200' in full[0]
    assert "verify=SUCCESS" in full[0]
    assert all("pppp" not in line for line in lines)


def test_the_error_log_does_not_carry_the_request_line_of_an_unverified_client(stack):
    with client(stack) as plain:
        plain.get("/api/v1/" + "q" * 7000)
    errors = (stack["root"] / "edge-log" / "error.log").read_text()
    assert "qqqq" not in errors


def test_the_installer_probe_command_gets_http_400_from_a_live_edge(stack):
    # the exact curl arguments of install-gateway.sh's probe_edge
    result = subprocess.run(["curl", "-sk", "-o", "/dev/null", "-w", "%{http_code}", "--connect-timeout", "2",
                             "--max-time", "5", stack["url"] + "/"], capture_output=True, text=True)
    assert result.stdout == "400"


def run_installer_probe(stack, call: str, **variables) -> subprocess.CompletedProcess:
    """Source the real install-gateway.sh and run `call` against the scratch stack with the real curl."""
    script = Path(__file__).resolve().parents[2] / "deploy" / "install-gateway.sh"
    settings = " ".join(f"{name}={shlex.quote(value)};" for name, value in variables.items())
    program = (f"source {shlex.quote(str(script))}; SOCKET={shlex.quote(str(stack['root'] / 'run' / 'gateway.sock'))}; "
               f"EDGE_URL={shlex.quote(stack['url'] + '/')}; PROBE_SECONDS=2; PROBE_SLEEP=0; {settings} "
               "systemctl() { return 0; }\n" + call)
    return subprocess.run(["bash", "-c", program], capture_output=True, text=True, cwd="/", timeout=30)


def test_the_installer_probes_accept_the_real_gateway_and_the_real_edge(stack):
    assert run_installer_probe(stack, "gateway_answers").returncode == 0
    assert run_installer_probe(stack, "probe_edge").returncode == 0


def test_the_installer_probes_refuse_a_gateway_that_answers_500_and_a_dead_socket(stack, tmp_path):
    sock = tmp_path / "broken.sock"
    import socketserver
    from http.server import BaseHTTPRequestHandler

    class Broken(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(500)
            self.send_header("Content-Length", "2")
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, *args):
            pass

        def address_string(self):
            return "unix"

    class Server(socketserver.UnixStreamServer):
        def get_request(self):
            request, _ = super().get_request()
            return request, ("unix", 0)

    server = Server(str(sock), Broken)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        assert run_installer_probe(stack, "gateway_answers", SOCKET=str(sock)).returncode != 0
    finally:
        server.shutdown()
        server.server_close()
    assert run_installer_probe(stack, "gateway_answers", SOCKET=str(tmp_path / "none.sock")).returncode != 0
