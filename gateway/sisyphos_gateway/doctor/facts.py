"""Measurements. Each reader returns plain numbers and names, or raises Unreadable; none of them judges (rules.py does)
and none returns log text: the report must be free of it by construction (spec §6)."""

import json
import os
import re
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

from .clean import clean
from .system import TimedOut, Unreadable, read, run

PANEL = "http://127.0.0.1:11435"
PROBE_FILE = Path("/run/sisyphos-doctor-probe/docker.json")
BACKUP_STATUS = Path("/var/lib/sisyphos-backup/status.json")
PCI_DEVICES = Path("/sys/bus/pci/devices")
GATE_LOG = Path("/var/log/sisyphos-edge/access.log")
GATE_LOG_BYTES = 8 * 1024 * 1024  # about 80 000 lines; a flood must not cost the report its time
NVIDIA, DISPLAY = "0x10de", "0x03"
PROBE_MAX_AGE = 15 * 60
OVERVIEW_MAX_AGE = 2 * 60
OWN_UNITS = ("llama-swap.service", "llama-swap-admin.service", "sisyphos-gateway.service", "sisyphos-edge.service")
REAL_FILESYSTEMS = {"ext2", "ext3", "ext4", "xfs", "btrfs", "f2fs", "vfat", "exfat", "ntfs3", "fuseblk", "zfs"}
NAME_TO_RESOLVE = "example.com"
_UNIT_IN_CGROUP = re.compile(r"/([^/]+\.(?:service|scope))(?:/|$)")


def disks() -> list[dict]:
    chosen: dict[str, str] = {}
    for line in read("/proc/mounts").splitlines():
        device, mount, kind = line.split()[:3]
        if kind in REAL_FILESYSTEMS and (device not in chosen or len(mount) < len(chosen[device])):
            chosen[device] = mount  # a sandbox shows one disk under several paths; the shortest is the real one
    found = []
    for mount in sorted(chosen.values()):
        try:
            stat = os.statvfs(mount.replace("\\040", " "))
        except OSError:
            continue
        if not stat.f_blocks:
            continue
        found.append({"mount": mount, "total_gb": round(stat.f_blocks * stat.f_frsize / 1024 ** 3, 1),
                      "free_gb": round(stat.f_bavail * stat.f_frsize / 1024 ** 3, 1),
                      "free_pct": round(100 * stat.f_bavail / stat.f_blocks, 1),
                      "free_inodes_pct": round(100 * stat.f_favail / stat.f_files, 1) if stat.f_files else None})
    if not found:
        raise Unreadable("disk listesi boş")
    return found


def disk_health() -> list[dict]:
    raw = run("busctl", "--json=short", "call", "org.freedesktop.UDisks2", "/org/freedesktop/UDisks2",
              "org.freedesktop.DBus.ObjectManager", "GetManagedObjects")
    try:
        objects = json.loads(raw)["data"][0]
    except (ValueError, KeyError, IndexError, TypeError) as exc:
        raise Unreadable("disk sağlığı cevabı anlaşılamadı") from exc

    def value(interface: dict, name: str):
        return (interface.get(name) or {}).get("data")

    found = []
    for interfaces in objects.values():
        drive = interfaces.get("org.freedesktop.UDisks2.Drive")
        nvme = interfaces.get("org.freedesktop.UDisks2.NVMe.Controller")
        ata = interfaces.get("org.freedesktop.UDisks2.Drive.Ata")
        if drive is None or (nvme is None and ata is None):
            continue
        item = {"model": clean(value(drive, "Model") or "?", 60)}
        if nvme is not None:
            item["warnings"] = [clean(w, 40) for w in value(nvme, "SmartCriticalWarning") or []]
            kelvin = value(nvme, "SmartTemperature")
        else:
            item["warnings"] = ["failing"] if value(ata, "SmartFailing") else []
            kelvin = value(ata, "SmartTemperature")
        item["temp_c"] = round(kelvin - 273) if kelvin else None
        found.append(item)
    return found


def memory() -> dict:
    rows = {name: int(rest.split()[0]) // 1024 for name, _, rest in
            (line.partition(":") for line in read("/proc/meminfo").splitlines())
            if name in ("MemTotal", "MemAvailable", "SwapTotal", "SwapFree")}
    return {"total_mb": rows["MemTotal"], "available_mb": rows["MemAvailable"],
            "available_pct": round(100 * rows["MemAvailable"] / rows["MemTotal"], 1),
            "swap_total_mb": rows.get("SwapTotal", 0), "swap_free_mb": rows.get("SwapFree", 0)}


def pressure() -> dict:
    """Share of the last 60 s in which work waited for a resource (kernel PSI): `some` task, or `full` = all of them."""
    found = {}
    for name in ("cpu", "memory", "io"):
        for line in read(f"/proc/pressure/{name}").splitlines():
            kind, *pairs = line.split()
            if (name, kind) != ("cpu", "full"):  # undefined for the whole system
                found[f"{name}_{kind}_pct"] = float(dict(p.split("=") for p in pairs)["avg60"])
    return found


def _process_snapshot() -> dict[str, tuple]:
    found = {}
    for pid in filter(str.isdigit, os.listdir("/proc")):
        try:
            text = Path(f"/proc/{pid}/stat").read_text(errors="replace")
        except OSError:
            continue  # it ended meanwhile
        fields = text[text.rindex(")") + 2:].split()
        found[pid] = (text[text.index("(") + 1:text.rindex(")")], int(fields[11]) + int(fields[12]), int(fields[19]),
                      int(fields[21]))
    return found


def _unit_of(pid: str) -> str:
    try:
        match = _UNIT_IN_CGROUP.search(Path(f"/proc/{pid}/cgroup").read_text(errors="replace").strip())
    except OSError:
        return ""
    return match.group(1) if match else ""


def processes(seconds: float = 1.5) -> list[dict]:
    """Every process that used CPU or holds much memory. Names and units only: a command line can hold a password."""
    ticks, page = os.sysconf("SC_CLK_TCK"), os.sysconf("SC_PAGE_SIZE")
    before = _process_snapshot()
    time.sleep(seconds)
    after = _process_snapshot()
    uptime = float(read("/proc/uptime").split()[0])
    found = []
    for pid, (name, used, started, pages) in after.items():
        if pid not in before or before[pid][2] != started:
            continue
        cores, memory_mb = (used - before[pid][1]) / ticks / seconds, pages * page >> 20
        if cores < 0.05 and memory_mb < 200:
            continue
        age = max(1.0, uptime - started / ticks)
        unit = _unit_of(pid)
        found.append({"name": clean(name, 40), "pid": int(pid), "unit": clean(unit, 80), "cores_now": round(cores, 2),
                      "cores_average": round(used / ticks / age, 2), "hours": round(age / 3600, 1),
                      "memory_mb": memory_mb, "own": unit in OWN_UNITS})
    return sorted(found, key=lambda p: -p["cores_now"])


def failed_units() -> list[str]:
    out = run("systemctl", "list-units", "--failed", "--plain", "--no-legend", "--no-pager")
    return [clean(line.split()[0], 120) for line in out.splitlines() if line.strip()]


def own_units() -> dict[str, str]:
    states = run("systemctl", "is-active", *OWN_UNITS, ok=(0, 3, 4)).split()
    if len(states) != len(OWN_UNITS):
        raise Unreadable("Sisyphos servislerinin durumu okunamadı")
    return dict(zip(OWN_UNITS, states))


def manager_states() -> dict[str, str]:
    """What NetworkManager believes about each device."""
    out = run("nmcli", "-t", "-f", "DEVICE,TYPE,STATE", "device")
    return dict(line.split(":")[0::2] for line in out.splitlines() if line.count(":") == 2)


def links() -> list[dict]:
    """Physical network cards, with the driver and the kernel's name of the device: that is where their errors are."""
    try:
        rows = json.loads(run("ip", "-j", "addr"))
    except ValueError as exc:
        raise Unreadable("ağ arayüzleri okunamadı") from exc
    try:
        manager = manager_states()
    except Unreadable:
        manager = {}  # the cards are still worth listing; the report asks manager_states on its own and says so
    found = []
    for row in rows:
        device = Path("/sys/class/net") / row["ifname"] / "device"
        if not device.exists():
            continue  # bridges, containers, tunnels
        driver = device / "driver"
        found.append({"name": row["ifname"], "wifi": (device.parent / "wireless").exists(),
                      "up": "UP" in row.get("flags", []), "carrier": "LOWER_UP" in row.get("flags", []),
                      "manager_state": manager.get(row["ifname"]),
                      "driver": driver.resolve().name if driver.exists() else None,
                      "bus": (device / "subsystem").resolve().name, "address": device.resolve().name})
    return found


def routing() -> dict:
    try:
        routes = json.loads(run("ip", "-j", "route", "show", "default") or "[]")
    except ValueError as exc:
        raise Unreadable("yönlendirme tablosu okunamadı") from exc
    return {"default_via": sorted({str(r.get("dev")) for r in routes})}


def names() -> dict:
    """Whether names resolve. `resolvectl` waits long for servers that do not answer, so a timeout usually means no. Only
    usually: on a slow machine, or without the system bus, it fails in the same way. So a no needs a second question that
    has nothing to do with the network; if that fails too, nothing is known."""
    try:
        if run("resolvectl", "query", "--legend=no", NAME_TO_RESOLVE, timeout=6, ok=(0, 1)).strip():
            return {"resolve": True}
    except TimedOut:
        pass
    run("resolvectl", "status", timeout=3)
    return {"resolve": False}


def _panel(path: str):
    try:
        with urllib.request.urlopen(PANEL + path, timeout=6) as response:  # noqa: S310 (fixed loopback address)
            return json.load(response)
    except (OSError, ValueError, urllib.error.URLError) as exc:
        raise Unreadable("panel cevap vermiyor") from exc


def panel() -> dict:
    """Whether the panel, and llama-swap behind it, answer. A service can be `active` and still hang."""
    try:
        _panel("/api/status")
    except Unreadable:
        return {"answers": False}
    return {"answers": True}


def gpus() -> list[dict]:
    def number(value):
        try:
            return float(value)
        except (TypeError, ValueError):
            return None
    overview = _panel("/api/overview")
    # The panel answers with an empty or an old list when nvidia-smi fails, e.g. after a driver update without a restart.
    if not overview.get("gpus") or time.time() - (number(overview.get("sampled_at")) or 0) > OVERVIEW_MAX_AGE:
        raise Unreadable("panel ekran kartlarını okuyamıyor (sürücü güncellendiyse yeniden başlatmak gerekir)")
    return [{"index": row.get("index"), "name": clean(row.get("name") or "?", 60), "temp_c": number(row.get("temperature")),
             "used_mb": number(row.get("used")), "total_mb": number(row.get("total")),
             "load_pct": number(row.get("utilization")), "fan_pct": number(row.get("fan")),
             "slowed_s": number(row.get("slowed_s"))} for row in overview["gpus"]]


def gpu_slots() -> int:
    """NVIDIA cards that are plugged in. The bus still shows a card its driver could not start; nvidia-smi leaves it out."""
    try:
        devices = list(PCI_DEVICES.iterdir())
    except OSError as exc:
        raise Unreadable("takılı kartların listesi okunamadı") from exc
    return sum(read(device / "vendor").strip() == NVIDIA and read(device / "class").startswith(DISPLAY) for device in devices)


def models() -> dict:
    states = {name: value.get("value") if isinstance(value, dict) else value
              for name, value in _panel("/api/status").items()}
    return {"known": len(states),
            "active": {clean(n, 80): clean(s, 20) for n, s in states.items() if s not in ("unloaded", "stopped", "unknown")}}


def containers() -> list[dict]:
    try:
        data = json.loads(read(PROBE_FILE))
        age, rows = time.time() - data["at"], data["containers"]
    except (ValueError, KeyError, TypeError) as exc:
        raise Unreadable("konteyner listesi bozuk") from exc
    if age > PROBE_MAX_AGE:
        raise Unreadable(f"konteyner listesi {age / 60:.0f} dakikalık")
    return [{"name": clean(r.get("name", "?"), 80), "state": clean(r.get("state", "?"), 20),
             "status": clean(r.get("status", ""), 60)} for r in rows]


def _tail(path: Path) -> list[str]:
    try:
        with path.open("rb") as log:
            size = log.seek(0, os.SEEK_END)
            log.seek(max(0, size - GATE_LOG_BYTES))
            lines = log.read().decode(errors="replace").splitlines()
    except OSError as exc:
        raise Unreadable("dış kapının günlüğü okunamadı") from exc
    return lines[1:] if size > GATE_LOG_BYTES else lines  # the first one is cut


def gate() -> dict:
    """The last day at the port that faces the internet: what paired devices asked, and who came without a valid
    certificate. Only counts: no address and no request line leaves this function."""
    since, now = time.time() - 86400, time.time()
    lines = _tail(GATE_LOG)
    rotated = GATE_LOG.with_name(GATE_LOG.name + ".1")
    if rotated.exists():
        lines = _tail(rotated) + lines
    refused, sources, answered, last = 0, set(), 0, None
    for line in lines:
        try:
            stamp, address, _ = line.split(" ", 2)
            at = datetime.fromisoformat(stamp).timestamp()
        except ValueError:
            continue
        if not since <= at <= now + 60:
            continue
        if line.endswith("verify=SUCCESS"):
            answered, last = answered + 1, at
        else:
            refused += 1
            sources.add(address)
    return {"refused": refused, "sources": len(sources), "answered": answered,
            "last_device": None if last is None else time.strftime("%Y-%m-%d %H:%M", time.localtime(last))}


def updates() -> dict:
    out = run("apt", "list", "--upgradable", timeout=20)
    marker = Path("/run/reboot-required")
    since = marker.stat().st_mtime if marker.exists() else None
    return {"packages": sum("/" in line for line in out.splitlines()),
            "reboot_since": time.strftime("%Y-%m-%d", time.localtime(since)) if since else None}


def backup() -> dict:
    """What the nightly backup wrote about itself (sisyphos_gateway/backup.py)."""
    try:
        status = json.loads(read(BACKUP_STATUS))
        good = status["good_at"]
        return {"hours": None if good is None else round((time.time() - good) / 3600, 1),
                "error": None if status["error"] is None else clean(status["error"], 160),
                "missing": [clean(path, 80) for path in status["missing"]][:10]}
    except (ValueError, KeyError, TypeError) as exc:
        raise Unreadable("yedek kaydı bozuk") from exc


def clock() -> dict:
    return {"synchronized": run("timedatectl", "show", "-p", "NTPSynchronized", "--value").strip() == "yes"}


def machine() -> dict:
    return {"uptime_days": round(float(read("/proc/uptime").split()[0]) / 86400, 1), "cpu_cores": os.cpu_count(),
            "load_1_5_15": [round(value, 2) for value in os.getloadavg()]}
