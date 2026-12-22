"""Approved repairs (doctor D4): what is offered, when one runs, and that the units and the rule allow nothing more."""

import asyncio
import re
import subprocess
import threading

import pytest

from sisyphos_gateway import repair
from sisyphos_gateway.doctor import rules
from sisyphos_gateway.doctor.client import DoctorUnavailable
from sisyphos_gateway.errors import ApiError
from tests.test_deploy import ROOT, SHA_NEW, SHA_OLD, calls, gateway
from tests.test_server_runs import FINDING, REPORT, FakeDoctor

BACKUP = {**FINDING, "id": "backup", "title": "Yedek alınamadı"}
UNITS = sorted({remedy.unit for remedy in repair.REMEDIES.values()})


def report(*findings, blind=()):
    return {**REPORT, "findings": list(findings), "unknown": [{"check": name, "reason": "x"} for name in blind]}


class Script:
    """The doctor's reports in order (the last one stays) and a unit that succeeds, fails or hangs."""

    def __init__(self, *reports, works=True):
        self.reports, self.started, self.works, self.gate = list(reports), [], works, None
        self.repairs = repair.Repairs(ask_report=self._report, start=self._start, sleep=self._sleep)

    async def _report(self, _socket):
        value = self.reports.pop(0) if len(self.reports) > 1 else self.reports[0]
        if isinstance(value, Exception):
            raise value
        return value

    async def _start(self, unit):
        self.started.append(unit)
        if self.gate:
            await self.gate.wait()
        return self.works

    async def _sleep(self, _seconds):
        await asyncio.sleep(0)

    async def run(self, finding="backup"):
        return await self.repairs.run(finding, "telefon", "s")


pytestmark = pytest.mark.anyio


async def test_the_finding_is_gone_after_the_repair():
    script = Script(report(BACKUP), report(BACKUP), report(FINDING))
    assert await script.run() == ("fixed", report(FINDING))
    assert script.started == ["sisyphos-repair-backup.service"]


async def test_a_finding_the_doctor_no_longer_sees_starts_nothing():
    script = Script(report(FINDING))
    with pytest.raises(ApiError) as refused:
        await script.run()
    assert (refused.value.status, refused.value.code, script.started) == (409, "repair_not_needed", [])


@pytest.mark.parametrize("finding", ["net_mismatch:wlp8s0", "service_failed:cups.service", "service_failed:sisyphos-gateway.service",
                                     "reboot_required", "busy_process:kwin_x11:1", "backup; reboot", ""])
async def test_a_finding_without_a_remedy_starts_nothing(finding):
    script = Script(report({**FINDING, "id": finding}))
    with pytest.raises(ApiError) as refused:
        await script.run(finding)
    assert (refused.value.status, script.started) == (422, [])


async def test_what_the_doctor_cannot_look_at_is_not_called_fixed(monkeypatch):
    monkeypatch.setattr(repair, "SETTLE_SECONDS", 0)
    assert (await Script(report(BACKUP), report(blind=["backup"])).run())[0] == "still"
    assert (await Script(report(BACKUP), report(BACKUP)).run())[0] == "still"
    assert (await Script(report(BACKUP), report(), works=False).run())[0] == "failed"


async def test_one_at_a_time_also_when_the_phone_stopped_waiting(monkeypatch):
    monkeypatch.setattr(repair, "RUN_SECONDS", 0.01)
    monkeypatch.setattr(repair, "SETTLE_SECONDS", 0)
    script = Script(report(BACKUP))
    script.gate = asyncio.Event()
    assert (await script.run())[0] == "running"
    with pytest.raises(ApiError) as refused:
        await script.run()
    assert (refused.value.status, refused.value.code) == (409, "repair_running")
    assert len(script.started) == 1
    script.gate.set()
    await asyncio.sleep(0.01)
    assert (await script.run())[0] == "still" and len(script.started) == 2


async def test_two_taps_at_once_start_one_repair():
    script = Script(report(BACKUP), report())
    results = await asyncio.gather(script.run(), script.run(), return_exceptions=True)
    assert len(script.started) == 1 and sum(isinstance(r, ApiError) for r in results) == 1


async def test_a_silent_doctor_starts_nothing_and_the_next_try_is_free():
    script = Script(DoctorUnavailable("yok"), report(BACKUP), report())
    with pytest.raises(DoctorUnavailable):
        await script.run()
    assert script.started == []
    assert (await script.run())[0] == "fixed"


async def test_the_unit_is_started_by_name_without_a_password_question(tmp_path, monkeypatch):
    (tmp_path / "systemctl").write_text('#!/bin/sh\necho "$@" > "$0.log"\n[ "$3" = good.service ]\n')
    (tmp_path / "systemctl").chmod(0o755)
    monkeypatch.setenv("PATH", f"{tmp_path}:/usr/bin:/bin")
    assert await repair.start_unit("good.service") is True
    assert (tmp_path / "systemctl.log").read_text() == "--no-ask-password start good.service\n"
    assert await repair.start_unit("bad.service") is False


def test_the_phone_sees_the_offer_and_the_result(client, device, settings, ctx):
    started = []

    async def start(unit):
        started.append(unit)
        server.report = report(FINDING)
        return True
    ctx.repairs._start = start
    with FakeDoctor(settings.doctor_socket) as server:
        threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        server.report = report(BACKUP, FINDING)
        offered = client.get("/api/v1/server/health", headers=device["headers"]).json()["findings"]
        assert [finding["repair"] for finding in offered] == [{"title": repair.BACKUP.title, "effect": repair.BACKUP.effect}, None]
        assert client.post("/api/v1/server/repairs", json={"finding": "backup"}).status_code == 401
        answer = client.post("/api/v1/server/repairs", headers=device["headers"], json={"finding": "backup"})
        assert answer.status_code == 200 and answer.json()["result"] == "fixed"
        assert [finding["id"] for finding in answer.json()["health"]["findings"]] == [FINDING["id"]]
        server.shutdown()
    assert started == ["sisyphos-repair-backup.service"]
    silent = client.post("/api/v1/server/repairs", headers=device["headers"], json={"finding": "backup"})
    assert (silent.status_code, silent.json()["error"]["code"]) == (503, "server_doctor_unavailable")


def test_every_remedy_belongs_to_a_finding_the_rules_can_make():
    units = {"llama-swap.service": "failed", "llama-swap-admin.service": "failed"}
    facts = {"own_units": units, "panel": {"answers": False}, "failed_units": ["sisyphos-speech.service"],
             "containers": [{"name": "sisyphos-searxng", "state": "dead", "status": "Dead"}],
             "backup": {"error": "x", "hours": None, "missing": []}}
    assert set(repair.REMEDIES) <= {finding["id"] for finding in rules.judge(facts)}


def test_the_advice_does_not_warn_against_the_repair_beside_it():
    advice = {finding["id"]: finding["advice"] for finding in rules.judge({"failed_units": ["sisyphos-speech.service", "cups.service"]})}
    assert "nedenini anlamadan" in advice["service_failed:cups.service"]
    assert "Yeniden başlatmak yeter" in advice["service_failed:sisyphos-speech.service"]


def test_the_units_the_rule_the_installer_and_the_code_name_the_same_repairs():
    rule = (ROOT / "deploy/polkit/50-sisyphos-repair.rules").read_text()
    script = (ROOT / "deploy/install-gateway.sh").read_text()
    assert sorted(re.findall(r'"(sisyphos-repair-[a-z]+\.service)"', rule)) == UNITS
    assert sorted(re.search(r"REPAIR_UNITS=\((.*)\)", script)[1].split()) == UNITS
    assert sorted(path.name for path in (ROOT / "deploy/systemd").glob("sisyphos-repair-*")) == UNITS
    assert 'action.lookup("verb") === "start"' in rule and 'subject.user === "sisyphos"' in rule and rule.count("Result.YES") == 1


@pytest.mark.parametrize("name", UNITS)
def test_a_repair_unit_has_a_fixed_command_and_is_accepted_by_systemd(name, tmp_path):
    text = (ROOT / "deploy/systemd" / name).read_text()
    commands = re.findall(r"^ExecStart=-?(.*)$", text, re.M)
    assert commands and all(re.fullmatch(r"/usr/bin/(systemctl|docker) [a-z .-]+", command) for command in commands)
    assert not re.search(r"%|\$|EnvironmentFile|reboot|poweroff", text) and "CollectMode=inactive-or-failed" in text
    (tmp_path / name).write_text(re.sub(r"(?m)^ExecStart=.*$", "ExecStart=/usr/bin/true", text))
    result = subprocess.run(["systemd-analyze", "verify", str(tmp_path / name)], capture_output=True, text=True, timeout=60)
    assert "repair" not in result.stderr, result.stderr


def test_the_repairs_come_and_go_with_the_release(tmp_path):
    body = r'''setup; echo active > "$T/gw-state"; echo active > "$T/edge-state"; mkdir -p "$T/polkit"
units="$PREFIX/releases/$SHA_NEW/repair-units"; mkdir -p "$units"; echo rule > "$units/50-sisyphos-repair.rules"
for name in "${REPAIR_UNITS[@]}"; do echo "$name" > "$units/$name"; done
switch_release "$SHA_NEW" > /dev/null; ls "$T/polkit" "$UNIT_DIR" > "$T/after-install"; rollback_release'''
    result, root = gateway(tmp_path, body, stdin="yes\n")
    assert result.returncode == 0, result.stderr
    installed = (root / "after-install").read_text()
    assert "50-sisyphos-repair.rules" in installed and all(name in installed for name in UNITS)
    assert (root / "opt/current").readlink().name == SHA_OLD != SHA_NEW
    assert list((root / "polkit").iterdir()) == [] and not list((root / "units").glob("sisyphos-repair-*"))
    assert "systemctl daemon-reload" in calls(root)
