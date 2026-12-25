"""Frees the graphics cards from what a crashed model leaves behind. llama-swap-sweep.timer runs it.

llama-swap knows only the process it started. When that one dies the model counts as stopped, but the workers of a vLLM
model can live on: they keep the memory of both cards, no other model starts, and unloading does not reach them. Every
model has a process group of its own, led by the process llama-swap started, so a group without its leader is a leftover.
The number of such a group cannot go to a new process while the group exists.
"""

import errno
import os
import signal
import sys
import time
from pathlib import Path

ROUTER = Path("/sys/fs/cgroup/system.slice/llama-swap.service/cgroup.procs")
GRACE = 10  # seconds: the workers of a model that is being stopped end a little after their leader


def leftovers(listed: Path) -> dict[int, dict[int, str]]:
    """The groups in the router's service whose leader is gone: group -> process -> command line."""
    try:
        pids = [int(pid) for pid in listed.read_text().split()]
    except OSError as error:
        if error.errno in (errno.ENOENT, errno.ENODEV):  # the router is off, and systemd ended all that was in its service
            return {}
        raise
    groups: dict[int, dict[int, str]] = {}
    for pid in pids:
        try:
            group = os.getpgid(pid)
            if group not in pids:
                command = Path(f"/proc/{pid}/cmdline").read_bytes().replace(b"\0", b" ")
                groups.setdefault(group, {})[pid] = command.decode(errors="replace").strip()
        except (ProcessLookupError, FileNotFoundError):
            pass  # it ended meanwhile
    return groups


def end(group: int, members: dict[int, str]) -> None:
    print(f"a model ended and left {len(members)} processes behind, ending them:",
          "; ".join(command[:80] for command in members.values()), flush=True)
    # No SIGTERM: a worker that hangs on a card does not hear it, and there is nothing to save. Python's resource tracker
    # ends by itself once the others are gone, and removes their shared memory first; so it gets a moment.
    for pid, command in members.items():
        if "resource_tracker" not in command:
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
    try:
        for _ in range(50):
            os.killpg(group, 0)
            time.sleep(0.2)
        os.killpg(group, signal.SIGKILL)
    except ProcessLookupError:
        pass  # the group is empty


def main(listed: Path = ROUTER) -> None:
    before = leftovers(listed)
    if not before:
        return
    time.sleep(GRACE)
    for group, members in leftovers(listed).items():
        if group in before:
            end(group, members)


if __name__ == "__main__":
    main(*map(Path, sys.argv[1:]))
