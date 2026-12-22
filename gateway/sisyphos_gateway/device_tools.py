"""Which phone tools each connected device offers (spec §3 hello.tools, plan P4a T3).

In memory only: after a gateway restart every phone says hello again.
"""

import re
from dataclasses import dataclass

MAX_TOOLS = 32
NAME = re.compile(r"^[a-z][a-z0-9_.]{0,63}$")
DECISIONS = ("auto", "ask")


@dataclass(frozen=True)
class OfferedTool:
    name: str
    version: int
    decision: str  # auto | ask: how the phone will decide, so the gateway picks the timeout (spec §11.9)


def parse_tools(raw) -> tuple[OfferedTool, ...]:
    """`hello.data.tools` → the offered tools. Anything malformed means no tools; it never refuses the hello."""
    if not isinstance(raw, list) or len(raw) > MAX_TOOLS:
        return ()
    offered: dict[str, OfferedTool] = {}
    for item in raw:
        if not isinstance(item, dict):
            return ()
        name, version, decision = item.get("name"), item.get("version"), item.get("decision")
        if (not isinstance(name, str) or not NAME.fullmatch(name) or type(version) is not int or version < 1
                or decision not in DECISIONS or name in offered):
            return ()
        offered[name] = OfferedTool(name, version, decision)
    return tuple(offered.values())


class DeviceTools:
    """Open event sockets per device and the tools of each device's newest hello."""

    def __init__(self) -> None:
        self._sockets: dict[str, int] = {}
        self._offered: dict[str, dict[str, OfferedTool]] = {}

    def attach(self, device_id: str, tools: tuple[OfferedTool, ...]) -> None:
        self._sockets[device_id] = self._sockets.get(device_id, 0) + 1
        self._offered[device_id] = {tool.name: tool for tool in tools}

    def detach(self, device_id: str) -> None:
        left = self._sockets.get(device_id, 0) - 1
        if left > 0:
            self._sockets[device_id] = left
            return
        self._sockets.pop(device_id, None)
        self._offered.pop(device_id, None)

    def is_connected(self, device_id: str | None) -> bool:
        return device_id is not None and device_id in self._sockets

    def offered(self, device_id: str | None) -> dict[str, OfferedTool]:
        return dict(self._offered.get(device_id, {})) if self.is_connected(device_id) else {}
