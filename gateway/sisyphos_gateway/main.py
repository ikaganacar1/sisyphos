"""Entry point. Production listens on a unix socket that only Nginx can open (spec §3, P1b D2)."""

import logging
import os
from collections.abc import Mapping

import uvicorn

from .api import create_app
from .config import Settings


def uvicorn_options(environ: Mapping[str, str]) -> dict:
    """Where and how uvicorn listens: the socket in SISYPHOS_UDS, else loopback TCP for development."""
    common = {"proxy_headers": False, "ws_ping_interval": 25, "ws_ping_timeout": 20, "ws_max_size": 65536,
              "timeout_graceful_shutdown": 10, "log_level": "info"}
    uds = environ.get("SISYPHOS_UDS")
    if uds:
        return {**common, "uds": uds}
    return {**common, "host": "127.0.0.1", "port": int(environ.get("SISYPHOS_PORT", "11450"))}


def configure_logging() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    for name in ("httpx", "httpcore"):  # one INFO line per request would fill the journal and expose URLs (E12)
        logging.getLogger(name).setLevel(logging.WARNING)


def run() -> None:
    configure_logging()
    uvicorn.run(create_app(Settings.from_env()), **uvicorn_options(os.environ))


if __name__ == "__main__":
    run()
