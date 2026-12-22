"""Persistent daily aggregates across the router and hardware samplers."""
import math
from collections import defaultdict
from contextlib import closing
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

ZONE_NAME = "Europe/Istanbul"
ZONE = ZoneInfo(ZONE_NAME)
SCOPES = {"gpu", "model", "requests"}
BATCH_SIZE = 500
MODEL_SAMPLES = ("memory_mib", "temperature", "kv_mib", "weights_mib", "kv_mib_per_rank", "weights_mib_per_rank")
MODEL_GAUGES = (
    *MODEL_SAMPLES, "recurrent_mib", "kv_utilization", "kv_used_mib_per_rank",
    "waiting", "processing", "engine_decode", "ttft_ms", "latency_ms",
)
TOKEN_METRICS = (
    "input_tokens", "output_tokens", "cache_tokens", "reasoning_tokens", "draft_tokens", "draft_acc_tokens",
    "prompt_per_second", "tokens_per_second",
)


def daily_date(timestamp):
    return datetime.fromtimestamp(timestamp, ZONE).date()


def add_sample(rollup, day, scope, entity, values):
    for metric, raw in values.items():
        if raw is None:
            continue
        try:
            value = float(raw)
        except (TypeError, ValueError):
            continue
        if not math.isfinite(value) or (metric != "temperature" and value < 0):
            continue
        key = (day, scope, entity, metric)
        count, total, peak = rollup.get(key, (0, 0, value))
        rollup[key] = (count + 1, total + value, max(peak, value))


def write_rollup(db, rollup):
    db.executemany("""
        INSERT INTO daily_metrics (day, scope, entity, metric, samples, total, peak)
        VALUES (?,?,?,?,?,?,?)
        ON CONFLICT(day, scope, entity, metric) DO UPDATE SET
            samples = daily_metrics.samples + excluded.samples,
            total = daily_metrics.total + excluded.total,
            peak = max(daily_metrics.peak, excluded.peak)
    """, ((*key, *values) for key, values in rollup.items()))


class DailyHistory:
    def __init__(self, connect):
        self.connect = connect
        with closing(connect()) as db, db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS daily_metrics (
                    day TEXT NOT NULL, scope TEXT NOT NULL, entity TEXT NOT NULL, metric TEXT NOT NULL,
                    samples INTEGER NOT NULL, total REAL NOT NULL, peak REAL NOT NULL,
                    PRIMARY KEY (scope, entity, day, metric)
                ) WITHOUT ROWID;
                CREATE INDEX IF NOT EXISTS daily_scope_day ON daily_metrics (scope, day);
                CREATE TABLE IF NOT EXISTS daily_latency (
                    day TEXT NOT NULL, entity TEXT NOT NULL, bucket INTEGER NOT NULL, samples INTEGER NOT NULL,
                    PRIMARY KEY (day, entity, bucket)
                ) WITHOUT ROWID;
                CREATE TABLE IF NOT EXISTS daily_labels (
                    scope TEXT NOT NULL, entity TEXT NOT NULL, label TEXT NOT NULL,
                    PRIMARY KEY (scope, entity)
                ) WITHOUT ROWID;
                CREATE TABLE IF NOT EXISTS daily_state (
                    key TEXT PRIMARY KEY, value INTEGER NOT NULL
                ) WITHOUT ROWID;
            """)
            db.execute("BEGIN IMMEDIATE")
            if not db.execute("SELECT 1 FROM daily_state WHERE key = 'model_backfill'").fetchone():
                rollup = {}
                for at, model, *values in db.execute("""
                    SELECT at, model, memory, temperature, kv, weights, kv_per_rank, weights_per_rank
                    FROM samples
                """):
                    add_sample(rollup, daily_date(at).isoformat(), "model", model, dict(zip(MODEL_SAMPLES, values)))
                write_rollup(db, rollup)
                db.execute("INSERT INTO daily_state VALUES ('model_backfill', 1)")

    def save_gauges(self, db, now, boards, models):
        if not boards and not models:
            return
        rollup = {}
        day = daily_date(now).isoformat()
        for board in boards:
            entity = board["uuid"]
            add_sample(rollup, day, "gpu", entity, {
                "memory_mib": board["used"], "load": board["utilization"],
                "temperature": board["temperature"], "power": board["power"],
            })
            db.execute("""
                INSERT INTO daily_labels VALUES ('gpu', ?, ?)
                ON CONFLICT(scope, entity) DO UPDATE SET label = excluded.label WHERE label <> excluded.label
            """, (entity, f"GPU {board['index']} · {board['name']}"))
        for model in models:
            if model["state"] != "ready":
                continue
            values = {key: model.get(key) for key in MODEL_GAUGES}
            utilization = values["kv_utilization"]
            if utilization is not None:
                values["kv_utilization"] = utilization * 100
                if values["kv_mib_per_rank"] is not None:
                    values["kv_used_mib_per_rank"] = utilization * values["kv_mib_per_rank"]
            add_sample(rollup, day, "model", model["model"], values)
        write_rollup(db, rollup)

    def activity_cursor(self):
        with closing(self.connect()) as db:
            row = db.execute("SELECT value FROM daily_state WHERE key = 'activity_cursor'").fetchone()
            return row["value"] if row else 0

    def reset_activity_cursor(self):
        with closing(self.connect()) as db, db:
            db.execute("DELETE FROM daily_state WHERE key = 'activity_cursor'")

    def save_activity(self, rows):
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            cursor = db.execute("SELECT value FROM daily_state WHERE key = 'activity_cursor'").fetchone()
            last = cursor["value"] if cursor else 0
            rollup = {}
            latency = defaultdict(int)
            for row in rows:
                if row["id"] <= last:
                    continue
                day = datetime.fromisoformat(row["timestamp"]).astimezone(ZONE).date().isoformat()
                status = row["resp_status_code"]
                success = 200 <= status < 300
                values = {"requests": 1, "errors": 0 if success else 1}
                entity = row.get("model") or "Bilinmeyen model"
                if success:
                    values.update({key: row["tokens"].get(key) for key in TOKEN_METRICS})
                    duration = row["duration_ms"]
                    values["latency_ms"] = duration
                    if duration >= 0:
                        # Log-spaced buckets keep historical P95 mergeable across models.
                        bucket = math.ceil(math.log2(duration) * 16) if duration else -1
                        latency[day, entity, bucket] += 1
                add_sample(rollup, day, "requests", entity, values)
                last = row["id"]
            write_rollup(db, rollup)
            db.executemany("""
                INSERT INTO daily_latency VALUES (?,?,?,?)
                ON CONFLICT(day, entity, bucket) DO UPDATE SET samples = samples + excluded.samples
            """, ((*key, count) for key, count in latency.items()))
            if rollup:
                db.execute("""
                    INSERT INTO daily_state VALUES ('activity_cursor', ?)
                    ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, (last,))

    def read(self, scope, entity, start, end):
        with closing(self.connect()) as db:
            entities = [dict(row) for row in db.execute("""
                SELECT DISTINCT m.entity AS id, coalesce(l.label, m.entity) AS label
                FROM daily_metrics AS m LEFT JOIN daily_labels AS l USING(scope, entity)
                WHERE m.scope = ? ORDER BY label
            """, (scope,))]
            if entity is None and scope != "requests" and entities:
                entity = entities[0]["id"]
            arguments = [scope, start.isoformat(), end.isoformat()]
            selection = ""
            if entity is not None:
                selection = " AND entity = ?"
                arguments.append(entity)
            points = defaultdict(list)
            for row in db.execute("""
                SELECT day, metric, sum(samples) AS samples, sum(total) AS total,
                       sum(total) / sum(samples) AS average, max(peak) AS peak
                FROM daily_metrics WHERE scope = ? AND day BETWEEN ? AND ?
            """ + selection + " GROUP BY day, metric ORDER BY day", arguments):
                point = dict(row)
                points[point.pop("metric")].append(point)
            if scope == "requests" and "latency_ms" in points:
                histogram = defaultdict(list)
                for row in db.execute("""
                    SELECT day, bucket, sum(samples) AS samples FROM daily_latency
                    WHERE day BETWEEN ? AND ?
                """ + selection + " GROUP BY day, bucket ORDER BY day, bucket", arguments[1:]):
                    histogram[row["day"]].append((row["bucket"], row["samples"]))
                for point in points["latency_ms"]:
                    ranked = histogram[point["day"]]
                    if sum(count for _, count in ranked) != point["samples"]:
                        continue
                    target = math.ceil(point["samples"] * .95)
                    for bucket, count in ranked:
                        target -= count
                        if target <= 0:
                            bound = 0 if bucket < 0 else 2 ** (bucket / 16)
                            point["p95"] = min(point["peak"], bound)
                            break
        return {
            "scope": scope, "entity": entity, "entities": entities,
            "start": start.isoformat(), "end": end.isoformat(), "timezone": ZONE_NAME,
            "metrics": dict(points),
        }


def period(start, end, days):
    today = datetime.now(ZONE).date()
    end = end or today
    start = start or (end - timedelta(days=days - 1))
    if not 0 <= (end - start).days < 366:
        raise ValueError("1–366 gün arasında bir tarih aralığı seçin.")
    return start, end
