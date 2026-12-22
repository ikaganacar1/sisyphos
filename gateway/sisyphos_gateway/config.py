import os
from dataclasses import dataclass
from pathlib import Path

from .doctor.client import SOCKET as DOCTOR_SOCKET
from .speech import SOCKET as SPEECH_SOCKET

PROJECT_ROOT = Path(__file__).resolve().parent.parent


@dataclass(frozen=True)
class Settings:
    state_dir: Path
    upstream_url: str = "http://127.0.0.1:11435"
    capabilities_file: Path = PROJECT_ROOT / "capabilities.yaml"
    model_disk: Path = Path("/mnt/2tb_ssd/gguf_models")
    max_upload_bytes: int = 20 * 1024 * 1024
    event_max_rows: int = 50_000
    event_max_days: int = 7
    monitor_interval: float = 10.0
    auth_cache_seconds: float = 5.0
    ws_recheck_seconds: float = 30.0
    busy_retry_seconds: float = 5.0
    busy_retry_limit: int = 12
    searxng_url: str | None = None
    doctor_socket: str = DOCTOR_SOCKET
    speech_socket: str = SPEECH_SOCKET
    tool_auto_seconds: float = 30.0  # how long the gateway waits for an auto tool (T6); not read from the environment
    tool_ask_seconds: float = 180.0  # ... and for one the user must approve

    @property
    def db_path(self) -> Path:
        return self.state_dir / "gateway.sqlite"

    @property
    def uploads_dir(self) -> Path:
        return self.state_dir / "uploads"

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            state_dir=Path(os.getenv("SISYPHOS_STATE", "/var/lib/sisyphos-gateway")),
            upstream_url=os.getenv("SISYPHOS_UPSTREAM", "http://127.0.0.1:11435"),
            capabilities_file=Path(os.getenv("SISYPHOS_CAPABILITIES", str(PROJECT_ROOT / "capabilities.yaml"))),
            model_disk=Path(os.getenv("SISYPHOS_MODEL_DISK", "/mnt/2tb_ssd/gguf_models")),
            searxng_url=os.getenv("SISYPHOS_SEARXNG") or None,
            doctor_socket=os.getenv("SISYPHOS_DOCTOR") or DOCTOR_SOCKET,
        )
