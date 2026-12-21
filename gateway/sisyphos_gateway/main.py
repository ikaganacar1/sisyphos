"""Entry point. Binds to loopback only: Nginx is the sole way in (spec §3)."""

import logging
import os

import uvicorn

from .api import create_app
from .config import Settings


def run() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    settings = Settings.from_env()
    uvicorn.run(create_app(settings), host="127.0.0.1", port=int(os.getenv("SISYPHOS_PORT", "11450")),
                proxy_headers=False, ws_ping_interval=25, ws_ping_timeout=20, ws_max_size=65536,
                timeout_graceful_shutdown=10, log_level="info")


if __name__ == "__main__":
    run()
