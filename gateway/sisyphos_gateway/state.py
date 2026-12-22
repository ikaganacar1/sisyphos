from dataclasses import dataclass, field


@dataclass
class AppState:
    settings: object
    store: object
    bus: object
    auth: object
    upstream: object
    catalog: object
    runs: object
    monitor: object
    device_tools: object
    repairs: object
    background: set = field(default_factory=set)  # strong refs for fire-and-forget tasks
