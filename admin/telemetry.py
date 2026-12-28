import asyncio
import csv
import logging
import re
import sqlite3
import subprocess
import time
from collections import defaultdict, deque
from contextlib import closing
from pathlib import Path
from urllib.parse import quote, urlencode, urlsplit

import httpx

from history import BATCH_SIZE, DailyHistory

LOG = logging.getLogger(__name__)
CGROUP = Path("/sys/fs/cgroup/system.slice/llama-swap.service/cgroup.procs")
GPU_FIELDS = ("index", "uuid", "name", "used", "total", "utilization", "temperature", "power", "fan", "power_limit")
GPU_QUERY = "index,uuid,name,memory.used,memory.total,utilization.gpu,temperature.gpu,power.draw,fan.speed,power.limit"
HEAT_QUERY = ("uuid,clocks_event_reasons.active,clocks_event_reasons_counters.sw_thermal_slowdown,"
              "clocks_event_reasons_counters.hw_thermal_slowdown")
IDLE = 0x1  # NVML: "nothing is running on the GPU and the clocks are dropping to Idle state"
HOUR = 3600
POLL_SECONDS = 10
SHORT_HISTORY = 36  # what every poll of the overview carries; the whole hour is asked for once
BUFFER = re.compile(r"\b(CUDA\d+)\s+(model|KV|RS) buffer size\s*=\s*([\d.]+) MiB")
VLLM_WEIGHTS = re.compile(r"Model loading (?:took|uses)\s+([\d.]+)\s*(Gi?B)")
VLLM_KV = re.compile(r"Available KV cache memory:\s*([\d.]+)\s*(Gi?B)")
METRIC = re.compile(r"^([a-zA-Z_:][\w:]*)(?:\{[^}]*\})?\s+([\d.eE+-]+)(?:\s|$)")


def query_smi(query):
    output = subprocess.run(
        ["/usr/bin/nvidia-smi", query, "--format=csv,noheader,nounits"],
        capture_output=True, text=True, timeout=5, check=True,
    ).stdout
    return csv.reader(output.splitlines(), skipinitialspace=True)


def gpu_reading():
    return [dict(zip(GPU_FIELDS, row)) for row in query_smi("--query-gpu=" + GPU_QUERY)]


def number(value):
    try:
        return float(value)
    except (ValueError, TypeError):
        return None


def heat_slowdowns():
    """Seconds each card has held itself back because of heat since the driver started, and whether it works right now.

    A query of its own: a driver that does not know a field answers none of them, and the cards must stay visible."""
    try:
        rows = [(row[0], int(row[1], 16), [value for field in row[2:] if (value := number(field)) is not None])
                for row in query_smi("--query-gpu=" + HEAT_QUERY)]
    except (OSError, ValueError, subprocess.SubprocessError):
        return {}
    # The largest and not the sum: the two may run at the same time.
    return {uuid: (max(counters) / 1e6, not reasons & IDLE) for uuid, reasons, counters in rows if counters}


def model_gpu_readings(gpus):
    if not CGROUP.exists():
        return {}
    pids = set(CGROUP.read_text().split())
    usage = {}
    # NVIDIA reports process allocations separately from graphics and other services.
    for row in query_smi("--query-compute-apps=gpu_uuid,pid,used_gpu_memory"):
        if len(row) == 3 and row[1] in pids and (memory := number(row[2])) is not None:
            usage[row[0]] = usage.get(row[0], 0) + memory
    return {gpu["index"]: {"memory": usage[gpu["uuid"]], "temperature": number(gpu["temperature"])}
            for gpu in gpus if gpu["uuid"] in usage}


def parse_buffers(text):
    buffers = {(device, kind): float(mib) for device, kind, mib in BUFFER.findall(text)}
    info = {}
    for key, kinds in {"weights_mib": {"model"}, "kv_mib": {"KV"}, "recurrent_mib": {"RS"}}.items():
        values = [v for (_, kind), v in buffers.items() if kind in kinds]
        if values:
            info[key] = sum(values)
    for key, pattern in (("weights_mib", VLLM_WEIGHTS), ("kv_mib", VLLM_KV)):
        match = pattern.search(text)
        if match:
            # vLLM emits one common rank's value. Keep the per-rank measurement explicit.
            value, unit = match.groups()
            info[key + "_per_rank"] = float(value) * (1024 if unit == "GiB" else 1e9 / 2**20)
    return info


def parse_metrics(body):
    values = {}
    for line in body.splitlines():
        if match := METRIC.match(line):
            name, value = match.groups()
            values[name] = values.get(name, 0) + float(value)
    stats = {}
    for key, names in {
        "waiting": ("vllm:num_requests_waiting", "llamacpp:requests_deferred"),
        "processing": ("vllm:num_requests_running", "llamacpp:requests_processing"),
        "kv_utilization": ("vllm:kv_cache_usage_perc", "llamacpp:kv_cache_usage_ratio"),
    }.items():
        for name in names:
            if name in values:
                stats[key] = values[name]
                break
    for key, name in (("ttft_ms", "vllm:time_to_first_token_seconds"),
                      ("latency_ms", "vllm:e2e_request_latency_seconds")):
        if values.get(name + "_count", 0):
            stats[key] = 1000 * values[name + "_sum"] / values[name + "_count"]
    tpot = "vllm:request_time_per_output_token_seconds"
    if values.get(tpot + "_sum", 0) > 0 and values.get(tpot + "_count", 0) > 0:
        stats["engine_decode"] = values[tpot + "_count"] / values[tpot + "_sum"]
    elif values.get("llamacpp:tokens_predicted_seconds_total", 0) > 0:
        stats["engine_decode"] = (
            values.get("llamacpp:tokens_predicted_total", 0) / values["llamacpp:tokens_predicted_seconds_total"]
        )
    return stats


class Telemetry:
    def __init__(self, folder):
        self.db = folder / "observations.sqlite"
        self.current = {"gpus": [], "active": []}
        self.buffers = {}
        self.board_history = defaultdict(lambda: deque(maxlen=HOUR // POLL_SECONDS))
        self.heat_seen = {}
        self.slowdowns = defaultdict(deque)
        self.maintenance = 0
        with closing(self.connect()) as db, db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS samples (
                    at INTEGER, model TEXT, memory REAL, temperature REAL,
                    kv REAL, weights REAL, kv_per_rank REAL, weights_per_rank REAL
                );
                CREATE INDEX IF NOT EXISTS sample_model ON samples (model, at);
                CREATE TABLE IF NOT EXISTS tuning (model TEXT PRIMARY KEY, payload TEXT);
                CREATE TABLE IF NOT EXISTS downloads (id TEXT PRIMARY KEY, payload TEXT);
            """)
        self.daily = DailyHistory(self.connect)

    def connect(self):
        db = sqlite3.connect(self.db, timeout=5)
        db.row_factory = sqlite3.Row
        return db

    def save_samples(self, rows, now, boards=(), models=()):
        with closing(self.connect()) as db, db:
            db.executemany("INSERT INTO samples VALUES (?,?,?,?,?,?,?,?)", rows)
            self.daily.save_gauges(db, now, boards, models)
            if now >= self.maintenance:
                db.execute("DELETE FROM samples WHERE at < ?", (now - 7 * 86400,))
                self.maintenance = now + 3600

    def history(self, model):
        with closing(self.connect()) as db:
            summary = db.execute("""
                SELECT count(*) AS samples, round(avg(memory), 1) AS memory_avg,
                       max(memory) AS memory_peak, round(avg(temperature), 1) AS temperature_avg,
                       max(kv) AS kv_mib, max(weights) AS weights_mib,
                       max(kv_per_rank) AS kv_mib_per_rank, max(weights_per_rank) AS weights_mib_per_rank
                FROM samples WHERE model = ?
            """, (model,)).fetchone()
            points = db.execute("""
                SELECT at, memory, temperature FROM samples
                WHERE model = ? ORDER BY at DESC LIMIT 96
            """, (model,)).fetchall()
        return {"summary": dict(summary), "history": [dict(p) for p in reversed(points)]}

    async def engine_data(self, client, model):
        proxy = urlsplit(model.get("proxy", ""))
        if proxy.scheme != "http" or proxy.hostname not in {"127.0.0.1", "localhost", "::1"} or not proxy.port:
            return {}
        data = {}
        # Direct backend metrics polling does not count as router traffic or reset TTL.
        try:
            response = await client.get(f"{proxy.scheme}://{proxy.netloc}/metrics", timeout=2)
            if response.is_success:
                data.update(parse_metrics(response.text))
        except httpx.HTTPError:
            pass
        name = model["model"]
        now = time.monotonic()
        stamp, buffers = self.buffers.get(name, (0, {}))
        if now - stamp > 60 or not stamp:
            captured = ""
            try:
                route = "/logs/stream/" + quote(name, safe="")
                async with client.stream("GET", route, timeout=httpx.Timeout(0.8, connect=1.5)) as log:
                    if log.is_success:
                        async for chunk in log.aiter_text():
                            captured += chunk
                            if len(captured) >= 96_000:
                                break
            except httpx.HTTPError:
                pass
            buffers = {**buffers, **parse_buffers(captured)}
            self.buffers[name] = (now, buffers)
        return {**data, **buffers}

    def slowed_last_hour(self, uuid, total, working, now):
        """Only the steps count that the card began and ended at work. The counter of a card with a bad fan ran on while
        it lay idle at 32 °C and its lowest clock, 1565 seconds in an hour (2026-12-28): there was nothing to slow."""
        before, worked = self.heat_seen.get(uuid, (total, False))
        self.heat_seen[uuid] = total, working
        slowed = self.slowdowns[uuid]
        if working and worked and total > before:  # smaller: the driver was restarted and counts from zero again
            slowed.append((now, total - before))
        while slowed and slowed[0][0] <= now - HOUR:
            slowed.popleft()
        return round(sum(seconds for _, seconds in slowed), 1)

    def last_hour(self):
        return {uuid: list(points) for uuid, points in self.board_history.items()}

    async def sample(self, client):
        try:
            gpus = await asyncio.to_thread(gpu_reading)
        except (OSError, subprocess.SubprocessError):
            gpus = []
        slowdowns = await asyncio.to_thread(heat_slowdowns)
        timestamp = int(time.time())
        for gpu in gpus:
            memory = number(gpu["used"])
            load = number(gpu["utilization"])
            self.board_history[gpu["uuid"]].append(
                {"at": timestamp, "memory": memory, "load": load, "temperature": number(gpu["temperature"])})
            gpu["history"] = list(self.board_history[gpu["uuid"]])[-SHORT_HISTORY:]
            heat = slowdowns.get(gpu["uuid"])
            gpu["slowed_s"] = None if heat is None else self.slowed_last_hour(gpu["uuid"], *heat, timestamp)
        try:
            response = await client.get("/running", timeout=2)
            response.raise_for_status()
            running = response.json()["running"]
        except (httpx.HTTPError, ValueError, KeyError):
            self.current = {"gpus": gpus, "active": [], "sampled_at": timestamp}
            await asyncio.to_thread(self.save_samples, (), timestamp, gpus)
            return
        # Attribution is unambiguous only while the router has a single loaded process tree.
        measurements = {}
        if len(running) == 1 and gpus and running[0]["state"] == "ready":
            try:
                measurements = await asyncio.to_thread(model_gpu_readings, gpus)
            except (OSError, subprocess.SubprocessError):
                pass
        rows = []
        active = []
        for model in running:
            name = model["model"]
            state = model["state"]
            if state != "ready":
                self.buffers.pop(name, None)
                active.append({"model": name, "state": state})
                continue
            stats = await self.engine_data(client, model)
            memory = sum(g["memory"] for g in measurements.values()) if measurements else None
            temps = [g["temperature"] for g in measurements.values() if g["temperature"] is not None]
            temp = sum(temps) / len(temps) if temps else None
            active.append({"model": name, "state": state, "memory_mib": memory,
                           "temperature": temp, "gpus": measurements, **stats})
            if memory is not None or "kv_mib" in stats or "kv_mib_per_rank" in stats:
                rows.append((timestamp, name, memory, temp, stats.get("kv_mib"),
                             stats.get("weights_mib"), stats.get("kv_mib_per_rank"),
                             stats.get("weights_mib_per_rank")))
        self.buffers = {k: v for k, v in self.buffers.items() if k in {row["model"] for row in active}}
        self.current = {"gpus": gpus, "active": active, "sampled_at": timestamp}
        await asyncio.to_thread(self.save_samples, rows, timestamp, gpus, active)

    async def sync_activity(self, client):
        # Fetch incrementally. min_id is inclusive on the router.
        for _ in range(4):
            cursor = await asyncio.to_thread(self.daily.activity_cursor)
            params = {"min_id": cursor + 1, "sort": "id", "order": "asc", "limit": BATCH_SIZE}
            try:
                response = await client.get("/api/metrics/activity?" + urlencode(params), timeout=4)
                response.raise_for_status()
                rows = response.json().get("data") or []
            except (httpx.HTTPError, ValueError):
                return
            if rows:
                await asyncio.to_thread(self.daily.save_activity, rows)
            elif cursor and await self.router_restarted(client, cursor):
                # The router's activity database was deleted or moved: its ids start again.
                await asyncio.to_thread(self.daily.reset_activity_cursor)
                continue
            if len(rows) < BATCH_SIZE:
                return

    async def router_restarted(self, client, cursor):
        params = {"sort": "id", "order": "desc", "limit": 1}
        try:
            response = await client.get("/api/metrics/activity?" + urlencode(params), timeout=4)
            response.raise_for_status()
            newest = response.json().get("data") or []
        except (httpx.HTTPError, ValueError):
            return False
        return bool(newest) and newest[0]["id"] < cursor

    async def run(self, client):
        while True:
            try:
                await self.sample(client)
                await self.sync_activity(client)
            except Exception:
                LOG.exception("Telemetry sample failed")
            await asyncio.sleep(POLL_SECONDS)
