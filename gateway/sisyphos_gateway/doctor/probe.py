"""Root's only part: write the container list to a file. No arguments, no input, one fixed command (spec §4).

Reading the Docker socket needs root-equivalent rights, so the doctor never gets it; it reads this file instead.
"""

import json
import os
import subprocess
import time
from pathlib import Path

TARGET = Path("/run/sisyphos-doctor-probe/docker.json")
FORMAT = '{"name":{{json .Names}},"state":{{json .State}},"status":{{json .Status}}}'
COMMAND = ("/usr/bin/docker", "ps", "--all", "--no-trunc", "--format", FORMAT)


def snapshot(output: str, at: float) -> dict:
    return {"at": int(at), "containers": [json.loads(line) for line in output.splitlines() if line.strip()][:200]}


def write(data: dict, target: Path = TARGET) -> None:
    fresh = target.with_suffix(".new")
    fresh.write_text(json.dumps(data, ensure_ascii=False))
    os.chmod(fresh, 0o644)  # container names are not secret on this machine
    os.replace(fresh, target)


def main() -> None:
    done = subprocess.run(COMMAND, capture_output=True, text=True, timeout=20, check=True, stdin=subprocess.DEVNULL,
                          env={"PATH": "/usr/bin:/bin", "HOME": "/nonexistent"})
    write(snapshot(done.stdout, time.time()))


if __name__ == "__main__":
    main()
