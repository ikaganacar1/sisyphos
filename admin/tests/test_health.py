"""The "Sağlık" page's request: the panel asks the doctor's unix socket for its report and for nothing else."""

import ast
import asyncio
import json
import os
import re
import socket
import threading
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
ACTION = {"X-Llama-Swap-Admin": "1"}
REPORT = {"version": 1, "at": "2026-12-22 20:06:06",
          "findings": [{"id": "reboot_required", "severity": "info", "title": "Yeniden başlatma bekliyor",
                        "evidence": "2026-12-09 tarihinden beri.", "advice": "Uygun bir zamanda yeniden başlat."}],
          "unknown": [{"check": "disk_health", "reason": "süre yetmedi"}, {"check": "yeni_kontrol", "reason": "x"}],
          "numbers": {"uptime_days": 18.0, "memory": None}}


class Doctor:
    """A doctor that notes what it was asked and answers with `answer` (bytes) after `delay` seconds."""

    def __init__(self, path):
        self.path, self.asked, self.delay = path, [], 0.0
        self.answer = json.dumps(REPORT).encode() + b"\n"
        self.hold = threading.Event()  # set: keep the connection open after the answer, as a stuck reader does
        self.server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.server.bind(str(path))
        self.server.listen(8)
        threading.Thread(target=self.run, daemon=True).start()

    def run(self):
        while True:
            try:
                connection, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.serve, args=(connection,), daemon=True).start()

    def serve(self, connection):
        with connection:
            self.asked.append(json.loads(connection.makefile("rb").readline()))
            time.sleep(self.delay)
            try:
                connection.sendall(self.answer)
            except OSError:
                return
            if self.hold.is_set():
                time.sleep(3)


@pytest.fixture
def doctor(tmp_path, monkeypatch):
    import health

    running = Doctor(tmp_path / "doctor.sock")
    monkeypatch.setattr(health, "SOCKET", str(running.path))
    yield running
    running.server.close()


def measure(panel, **headers):
    return panel.post("/api/health-report", headers={**ACTION, **headers})


def test_the_report_comes_through_with_names_for_what_could_not_be_read(panel, doctor):
    response = measure(panel)
    assert response.status_code == 200
    body = response.json()
    assert body["at"] == REPORT["at"] and body["findings"] == REPORT["findings"] and body["numbers"] == REPORT["numbers"]
    assert body["unknown"] == [{"name": "disk sağlığı", "reason": "süre yetmedi"}, {"name": "yeni_kontrol", "reason": "x"}]
    assert doctor.asked == [{"op": "report"}]


def test_the_browser_cannot_choose_what_the_doctor_is_asked(panel, doctor):
    panel.post("/api/health-report?op=tool&name=server.logs", headers=ACTION, json={"op": "tool", "name": "server.logs"})
    assert doctor.asked == [{"op": "report"}]


def test_another_site_cannot_start_a_measurement(panel, doctor):
    assert panel.post("/api/health-report").status_code == 403  # a form or an image cannot add the header
    assert measure(panel, Origin="https://evil.example").status_code == 403
    assert panel.get("/api/health-report", headers=ACTION).status_code != 200
    assert doctor.asked == []
    assert measure(panel, Origin="http://panel.test:11435").status_code == 200


def test_an_answer_is_complete_at_its_line_end_even_if_the_connection_stays_open(panel, doctor):
    doctor.hold.set()
    start = time.monotonic()
    assert measure(panel).status_code == 200
    assert time.monotonic() - start < 2


@pytest.mark.parametrize("answer, words", [
    (b'{"at": "20', "yarım"), (b"", "yarım"), (b"nope\n", "anlaşılamadı"), (b"[1]\n", "anlaşılamadı"),
    (b'{"error": "unknown operation"}\n', "anlaşılamadı"), (b'{"findings": {}, "unknown": []}\n', "anlaşılamadı"),
    (b'{"findings": [], "unknown": ["x"]}\n', "anlaşılamadı"),
    (b'{"findings": "' + b"x" * 1_100_000 + b'"}\n', "uzun"),
])
def test_a_broken_answer_is_a_sentence_not_an_empty_report(panel, doctor, answer, words):
    doctor.answer = answer
    response = measure(panel)
    assert response.status_code == 503 and words in response.json()["detail"]


def test_without_a_doctor_the_page_says_so_and_the_panel_goes_on(panel, tmp_path, monkeypatch):
    import health

    monkeypatch.setattr(health, "SOCKET", str(tmp_path / "missing.sock"))
    response = measure(panel)
    assert response.status_code == 503 and "çalışmıyor" in response.json()["detail"]
    assert panel.get("/api/overview").status_code == 200


@pytest.mark.skipif(os.geteuid() == 0, reason="root may open every socket")
def test_a_missing_permission_is_named(panel, doctor):
    doctor.path.chmod(0o000)
    response = measure(panel)
    assert response.status_code == 503 and "izni yok" in response.json()["detail"]


def test_a_doctor_that_never_answers_is_given_up(panel, doctor, monkeypatch):
    import health

    monkeypatch.setattr(health, "TIMEOUT", 0.2)
    doctor.delay = 2
    response = measure(panel)
    assert response.status_code == 503 and "zamanında" in response.json()["detail"]


def test_the_panel_answers_others_while_the_doctor_measures(panel, doctor):
    # The doctor asks the panel for the cards and the models: a panel that waits for it would wait for itself.
    doctor.delay = 1.0
    answers = []
    worker = threading.Thread(target=lambda: answers.append(measure(panel).status_code))
    worker.start()
    time.sleep(0.3)
    start = time.monotonic()
    assert panel.get("/api/overview").status_code == 200
    assert time.monotonic() - start < 0.5
    worker.join()
    assert answers == [200]


def test_requests_at_the_same_time_share_one_measurement_and_a_later_one_measures_again(doctor):
    from health import Reports

    async def scenario():
        reports = Reports()
        doctor.delay = 0.3
        first = asyncio.create_task(reports.get())
        await asyncio.sleep(0.05)
        second, third = asyncio.create_task(reports.get()), asyncio.create_task(reports.get())
        await asyncio.sleep(0.05)
        first.cancel()  # a closed tab does not take the others' answer with it
        assert (await second)["at"] == (await third)["at"] == REPORT["at"]
        shared = len(doctor.asked)
        await reports.get()
        return shared, len(doctor.asked)

    assert asyncio.run(scenario()) == (1, 2)


def test_a_failed_measurement_is_not_kept(doctor):
    from health import DoctorUnavailable, Reports

    async def scenario():
        reports = Reports()
        good, doctor.answer = doctor.answer, b"nope\n"
        with pytest.raises(DoctorUnavailable):
            await reports.get()
        doctor.answer = good
        return await reports.get()

    assert asyncio.run(scenario())["at"] == REPORT["at"]


def test_the_names_are_the_doctors_own():
    from health import CHECK_NAMES

    tree = ast.parse((ROOT / "gateway/sisyphos_gateway/doctor/report.py").read_text())
    own = next(ast.literal_eval(line.value) for line in tree.body
               if isinstance(line, ast.Assign) and line.targets[0].id == "CHECK_NAMES")
    assert CHECK_NAMES == own


def test_every_script_of_the_page_is_served(panel):
    scripts = re.findall(r'<script src="([^"]+)"', panel.get("/").text)
    assert len(scripts) > 8
    assert {name: panel.get(name).status_code for name in scripts} == {name: 200 for name in scripts}


def test_the_page_and_its_script_are_served(panel):
    page = panel.get("/").text
    assert 'href="#health"' in page and 'id="page-health"' in page and "/assets/health.js" in page
    script = panel.get("/assets/health.js")
    assert script.status_code == 200 and "innerHTML" not in script.text
