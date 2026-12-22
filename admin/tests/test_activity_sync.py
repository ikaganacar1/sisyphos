import asyncio
import time
from datetime import datetime, timezone

import pytest

from history import daily_date
from telemetry import Telemetry


class Router:
    """Answers /api/metrics/activity like llama-swap: ids ascending, min_id inclusive."""

    def __init__(self, ids):
        self.ids = ids
        self.queries = []

    async def get(self, url, timeout=None):
        from urllib.parse import parse_qs, urlsplit
        query = {k: v[0] for k, v in parse_qs(urlsplit(url).query).items()}
        self.queries.append(query)
        rows = [self.row(i) for i in self.ids if i >= int(query.get("min_id", 0))]
        rows.sort(key=lambda row: row["id"], reverse=query.get("order") == "desc")
        rows = rows[:int(query["limit"])]
        return Response({"data": rows})

    @staticmethod
    def row(i):
        return {"id": i, "timestamp": datetime.now(timezone.utc).isoformat(), "resp_status_code": 200,
                "model": "alpha", "duration_ms": 100, "tokens": {"input_tokens": 1, "output_tokens": 2}}


class Response:
    def __init__(self, data):
        self.data = data

    def raise_for_status(self):
        pass

    def json(self):
        return self.data


def requests_counted(store):
    today = daily_date(time.time())  # the panel's own day (Istanbul), not this machine's: they differ for three hours in UTC
    return store.daily.read("requests", "alpha", today, today)["metrics"]["requests"][0]["total"]


def test_counting_resumes_after_the_router_database_restarts(tmp_path):
    store = Telemetry(tmp_path)
    client = Router(range(1, 51))
    asyncio.run(store.sync_activity(client))
    assert store.daily.activity_cursor() == 50
    assert requests_counted(store) == 50
    # The router's activity database was deleted: ids start again at 1.
    client.ids = [1, 2, 3]
    asyncio.run(store.sync_activity(client))
    assert requests_counted(store) == 53
    assert store.daily.activity_cursor() == 3


def test_no_new_requests_leaves_the_cursor_alone(tmp_path):
    store = Telemetry(tmp_path)
    client = Router(range(1, 6))
    asyncio.run(store.sync_activity(client))
    asyncio.run(store.sync_activity(client))
    assert store.daily.activity_cursor() == 5
    assert requests_counted(store) == 5
