import stat
import sys
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient

from sisyphos_gateway import reader
from sisyphos_gateway.api import create_app
from sisyphos_gateway.config import Settings
from sisyphos_gateway.store import Store
from tests.certs import auth_headers, make_cert
from tests.fake_upstream import FakeUpstream

CAPABILITIES = ("default_text: muse-fast\ndefault_vision: qwen3.8-27b\n"
                "models:\n  qwen3.8-27b:\n    vision: true\n    verified: false\n")


@pytest.fixture
def anyio_backend():
    return "asyncio"


@pytest.fixture
def settings(tmp_path):
    capabilities = tmp_path / "capabilities.yaml"
    capabilities.write_text(CAPABILITIES)
    return Settings(state_dir=tmp_path / "state", capabilities_file=capabilities, model_disk=tmp_path,
                    doctor_socket=str(tmp_path / "doctor.sock"),  # never this machine's own doctor
                    speech_socket=str(tmp_path / "speech.sock"),
                    busy_retry_seconds=0.01, busy_retry_limit=2, ws_recheck_seconds=0.2, auth_cache_seconds=0.0)


@pytest.fixture
def fake():
    return FakeUpstream()


@pytest.fixture
def client(settings, fake):
    app = create_app(settings, upstream_transport=httpx.ASGITransport(app=fake.app), background=False)
    with TestClient(app) as test_client:
        yield test_client


@pytest.fixture
def ctx(client):
    return client.app.state.ctx


@pytest.fixture
def device(ctx):
    cert = make_cert("test-phone")
    ctx.store.add_device("test-phone", cert["sha256"], cert["serial"])
    return {"cert": cert, "headers": auth_headers(cert)}


@pytest.fixture
def store(tmp_path):
    value = Store(tmp_path / "db.sqlite")
    yield value
    value.close()


GATEWAY_DIR = Path(__file__).resolve().parents[1]


@pytest.fixture(scope="session")
def worktree_extractor(tmp_path_factory) -> str:
    """A launcher for the extractor child that runs THIS checkout's code.

    The child is started as `python -I -m sisyphos_gateway.extract ...`; `-I` ignores PYTHONPATH and the working
    directory, so it would import whatever copy of the package the virtualenv has installed (an editable install of
    some other checkout). The launcher drops `-I -m <module>` and starts the same interpreter, still isolated, with this
    checkout's directory first on the path.
    """
    launcher = tmp_path_factory.mktemp("extractor") / "python"
    launcher.write_text(
        "#!/bin/sh\nshift 3\n"
        f"exec {sys.executable} -I -c 'import sys; sys.path.insert(0, \"{GATEWAY_DIR}\"); "
        "from sisyphos_gateway import extract; sys.exit(extract.main(sys.argv[1:]))' \"$@\"\n")
    launcher.chmod(launcher.stat().st_mode | stat.S_IXUSR)
    return str(launcher)


@pytest.fixture(autouse=True)
def extractor_child_is_this_checkout(monkeypatch, worktree_extractor):
    monkeypatch.setattr(reader, "sys", SimpleNamespace(executable=worktree_extractor))
