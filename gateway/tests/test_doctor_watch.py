"""The doctor's serious findings become alerts on the phone: once, confirmed, and only over when that was seen."""

import asyncio
import dataclasses
from pathlib import Path
from types import SimpleNamespace

import pytest

from sisyphos_gateway.doctor import client
from sisyphos_gateway.doctor.report import READERS
from sisyphos_gateway.doctorwatch import CONFIRM_SECONDS, EVERY_SECONDS, FIRST_SECONDS, RESTS_ON, RULE, DoctorWatch
from sisyphos_gateway.events import EventBus
from sisyphos_gateway.store import ALL_DEVICES

pytestmark = pytest.mark.anyio


def finding(name, severity="warning"):
    return {"id": name, "severity": severity, "title": f"T {name}", "evidence": "Kanıt.", "advice": "Öneri."}


def report(*findings, unknown=()):
    return {"findings": list(findings), "unknown": [{"check": name, "reason": "x"} for name in unknown]}


@pytest.fixture
def rig(store, settings):
    state = SimpleNamespace(reports=[], slept=[])

    async def ask(path):
        assert path == settings.doctor_socket
        value = state.reports.pop(0) if len(state.reports) > 1 else state.reports[0]
        if isinstance(value, BaseException):
            raise value
        return value

    async def sleep(seconds):
        state.slept.append(seconds)
    state.watch = DoctorWatch(store=store, bus=EventBus(store), settings=settings, ask_report=ask, sleep=sleep)
    state.alerts = lambda: {a["subject"]: a["level"] for a in store.open_alerts() if a["rule"] == RULE}
    state.events = lambda: [(e["type"], e["data"]["subject"]) for e in store.events_after(0, device_id=ALL_DEVICES)]
    return state


async def test_a_serious_finding_is_told_once_after_it_was_seen_twice(rig, store):
    rig.reports = [report(finding("disk_health:SSD", "critical"), finding("service_failed:x.service"))]
    await rig.watch.look()
    assert rig.slept == [CONFIRM_SECONDS]
    assert rig.alerts() == {"disk_health:SSD": "critical", "service_failed:x.service": "warning"}
    assert store.open_alerts()[0]["body"] == "Kanıt. Öneri."
    await rig.watch.look()
    assert rig.slept == [CONFIRM_SECONDS]  # nothing new: no second look
    assert rig.events() == [("monitor.alert", "disk_health:SSD"), ("monitor.alert", "service_failed:x.service")]


async def test_a_dead_card_is_told_and_stays_open_while_the_cards_cannot_be_read(rig):
    rig.reports = [report(finding("gpu_missing", "critical"))]
    await rig.watch.look()
    assert rig.alerts() == {"gpu_missing": "critical"}
    for check in ("gpus", "gpu_slots"):
        rig.reports = [report(unknown=[check])]
        await rig.watch.look()
        assert rig.alerts() == {"gpu_missing": "critical"}
    rig.reports = [report()]
    await rig.watch.look()
    assert rig.alerts() == {}


async def test_what_is_gone_a_minute_later_is_not_told(rig):
    rig.reports = [report(finding("container_bad:web")), report()]
    await rig.watch.look()
    assert rig.alerts() == {} and rig.events() == []


async def test_something_that_appears_only_in_the_second_look_waits_for_the_next_hour(rig):
    rig.reports = [report(finding("container_bad:web")), report(finding("container_bad:web"), finding("clock"))]
    await rig.watch.look()
    assert set(rig.alerts()) == {"container_bad:web"}


async def test_nuisances_notes_and_the_monitors_own_alerts_stay_in_the_report(rig, settings):
    disk = Path(settings.model_disk)
    while not disk.is_mount():
        disk = disk.parent
    rig.reports = [report(finding("busy_process:kwin:1"), finding("net_mismatch:wlp8s0"), finding("gpu_hot:0"),
                          finding("panel_down", "critical"), finding("updates", "info"), finding(f"disk_full:{disk}", "critical"))]
    await rig.watch.look()
    assert rig.alerts() == {} and rig.slept == []


async def test_an_alert_ends_when_its_place_was_looked_at_and_is_fine(rig):
    rig.reports = [report(finding("backup"), finding("clock"))]
    await rig.watch.look()
    rig.reports = [report(unknown=["backup"])]  # the clock was seen, the backup's record could not be read
    await rig.watch.look()
    assert set(rig.alerts()) == {"backup"}
    rig.reports = [report()]
    await rig.watch.look()
    assert rig.alerts() == {}
    assert rig.events()[-2:] == [("monitor.resolved", "clock"), ("monitor.resolved", "backup")]


async def test_without_a_doctor_nothing_opens_and_nothing_ends(rig, monkeypatch):
    rig.reports = [report(finding("clock"))]
    await rig.watch.look()
    rig.slept.clear()
    rig.reports = [client.DoctorUnavailable("Doktor servisi çalışmıyor."), RuntimeError("x"), asyncio.CancelledError()]
    with pytest.raises(asyncio.CancelledError):
        await rig.watch.run()
    assert set(rig.alerts()) == {"clock"} and rig.slept == [FIRST_SECONDS, EVERY_SECONDS, EVERY_SECONDS]


async def test_the_monitor_leaves_the_doctors_alerts_alone(rig, store, settings):
    from sisyphos_gateway.monitor import Monitor
    from tests.fake_upstream import FakeUpstream
    import httpx
    from sisyphos_gateway.upstream import Upstream
    rig.reports = [report(finding("clock"))]
    await rig.watch.look()
    upstream = Upstream("http://panel", transport=httpx.ASGITransport(app=FakeUpstream().app))
    monitor = Monitor(upstream=upstream, store=store, bus=EventBus(store), settings=dataclasses.replace(settings))
    await monitor.tick()
    await upstream.aclose()
    assert set(rig.alerts()) == {"clock"}
    assert [a["title"] for a in monitor.snapshot["alerts"] if a["rule"] == RULE] == ["T clock"]  # the phone's server screen


def test_every_finding_rests_on_checks_that_exist():
    assert {check for checks in RESTS_ON.values() for check in checks} <= set(READERS)
