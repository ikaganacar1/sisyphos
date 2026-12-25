import copy

import pytest

from sisyphos_gateway.doctor.rules import judge

CARD = {"name": "wlp1s0", "wifi": True, "up": True, "carrier": True, "manager_state": "connected", "driver": "ath_pci",
        "bus": "pci", "address": "0000:08:00.0"}
HEALTHY = {
    "disks": [{"mount": "/", "total_gb": 450.0, "free_gb": 120.0, "free_pct": 26.0, "free_inodes_pct": 90.0},
              {"mount": "/boot/efi", "total_gb": 0.5, "free_gb": 0.5, "free_pct": 98.0, "free_inodes_pct": None}],
    "disk_health": [{"model": "SSD", "warnings": [], "temp_c": 44}],
    "memory": {"total_mb": 32000, "available_mb": 24000, "available_pct": 75.0, "swap_total_mb": 2048,
               "swap_free_mb": 2000},
    "pressure": {"cpu_some_pct": 0.0, "memory_some_pct": 0.0, "memory_full_pct": 0.0, "io_some_pct": 0.0,
                 "io_full_pct": 0.0},
    "processes": [{"name": "python3", "pid": 1, "unit": "llama-swap.service", "cores_now": 6.0, "cores_average": 3.0,
                   "hours": 9.0, "memory_mb": 9000, "own": True}],
    "failed_units": [], "panel": {"answers": True}, "own_units": {"llama-swap.service": "active"}, "restarts": {"x.service": 2}, "links": [CARD],
    "routing": {"default_via": ["enp1s0"]}, "names": {"resolve": True}, "driver_errors": [], "disk_errors": 0,
    "gpus": [{"index": "0", "temp_c": 84.0}, {"index": "1", "temp_c": None}], "gpu_slots": 2,
    "containers": [{"name": "web", "state": "running", "status": "Up 2 days (healthy)"},
                   {"name": "old", "state": "exited", "status": "Exited (143) 4 months ago"}],
    "updates": {"packages": 0, "reboot_since": None}, "clock": {"synchronized": True}, "oom_kills": 0,
    "gpu_errors": {"incidents": 0, "codes": [], "last": None}, "backup": {"hours": 20.0, "error": None, "missing": []},
}


def ids(**changes) -> dict[str, str]:
    return {f["id"]: f["severity"] for f in judge({**copy.deepcopy(HEALTHY), **changes})}


def disk(**changes) -> list[dict]:
    return [{**HEALTHY["disks"][0], **changes}]


def test_a_healthy_server_has_no_findings_even_while_a_model_is_busy():
    assert ids() == {}


def test_nothing_measured_gives_nothing_and_does_not_fail():
    assert judge({}) == []


@pytest.mark.parametrize("free_pct, free_gb, total_gb, expected", [
    (5.0, 22.5, 450.0, None), (4.9, 22.1, 450.0, "warning"), (2.9, 13.0, 450.0, "critical"),
    (6.0, 19.9, 332.0, "warning"),  # under the gateway's 20 GiB floor on a large disk
    (20.0, 10.0, 50.0, None),  # a small disk has no floor
])
def test_disk_space_limits(free_pct, free_gb, total_gb, expected):
    assert ids(disks=disk(free_pct=free_pct, free_gb=free_gb, total_gb=total_gb)).get("disk_full:/") == expected


def test_running_out_of_files_counts_as_a_full_disk_and_says_so():
    finding = judge({"disks": disk(free_inodes_pct=2.0)})[0]
    assert finding["severity"] == "critical" and "dosya hakkının" in finding["evidence"]


def test_a_disk_that_reports_a_failure_is_critical():
    assert ids(disk_health=[{"model": "SSD", "warnings": ["spare"], "temp_c": 50}]) == {"disk_health:SSD": "critical"}


def test_full_swap_with_free_memory_is_only_information():
    memory = {**HEALTHY["memory"], "swap_free_mb": 0}
    assert ids(memory=memory) == {"swap_full": "info"}
    assert ids(memory={**memory, "available_pct": 9.0}) == {"memory_low": "warning"}
    assert ids(memory=memory, pressure={**HEALTHY["pressure"], "memory_full_pct": 5.0}) == {"memory_low": "warning"}


def test_a_server_without_swap_is_fine():
    assert ids(memory={**HEALTHY["memory"], "swap_total_mb": 0, "swap_free_mb": 0}) == {}


def test_kills_and_disk_stalls():
    assert ids(oom_kills=2) == {"oom_kill": "warning"}
    assert ids(pressure={**HEALTHY["pressure"], "io_full_pct": 20.0}) == {"io_stall": "warning"}


@pytest.mark.parametrize("changes, expected", [
    ({}, "warning"), ({"own": True}, None), ({"cores_now": 0.8}, None), ({"hours": 0.9}, None),
    ({"cores_average": 0.2}, "info"),  # up for weeks, spinning only since a while: seen, but not called lasting
    ({"cores_average": 0.001}, None)])  # busy for this moment only
def test_a_busy_process_must_be_busy_now_and_for_long_and_not_ours(changes, expected):
    process = {"name": "kwin", "pid": 5, "unit": "session-5.scope", "cores_now": 1.0, "cores_average": 0.5,
               "hours": 400.0, "memory_mb": 100, "own": False, **changes}
    assert ids(processes=[process]).get("busy_process:kwin:5") == expected


@pytest.mark.parametrize("state, title, words", [
    ({"hours": 72.0, "error": None, "missing": []}, None, ""),
    ({"hours": 73.0, "error": None, "missing": []}, "Yedek eskidi", "3 gün önce"),
    ({"hours": 5.0, "error": "Yedek diski bağlı değil.", "missing": []}, "Yedek alınamadı", "Yedek diski bağlı değil. Son sağlam yedek 5 saat önce."),
    ({"hours": None, "error": "x", "missing": []}, "Yedek alınamadı", "hiç alınmadı"),
    ({"hours": 5.0, "error": None, "missing": ["/etc/sisyphos"]}, "Yedek eksik", "/etc/sisyphos"),
    (None, None, "")])  # not read: that is said under "unknown", not here
def test_backup(state, title, words):
    found = [f for f in judge({**copy.deepcopy(HEALTHY), "backup": state}) if f["id"] == "backup"]
    assert [f["title"] for f in found] == ([title] if title else [])
    assert not found or words in found[0]["evidence"] and found[0]["severity"] == "warning"


def test_a_failed_backup_is_told_once():
    assert ids(failed_units=["sisyphos-backup.service"], backup={"hours": 5.0, "error": "x", "missing": []}) == {"backup": "warning"}


def test_decimals_are_written_the_turkish_way():
    process = {"name": "kwin", "pid": 5, "unit": "session-5.scope", "cores_now": 1.0, "cores_average": 0.5,
               "hours": 36.0, "memory_mb": 100, "own": False}
    (finding,) = judge({"processes": [process]})
    assert finding["evidence"] == "Şu an 1 çekirdek, 1,5 gündür ortalama 0,5."


def test_services():
    assert ids(failed_units=["cups.service"]) == {"service_failed:cups.service": "warning"}
    broken = ids(own_units={"llama-swap.service": "failed"}, failed_units=["llama-swap.service"])
    assert broken == {"own_service:llama-swap.service": "critical"}  # said once, with the higher severity
    assert ids(panel={"answers": False}) == {"panel_down": "critical"}
    assert ids(restarts={"x.service": 3}) == {"service_flapping:x.service": "warning"}


def test_a_card_that_is_plugged_in_but_does_not_work():
    one = [{"index": "0", "temp_c": 40.0}]
    found = judge({**copy.deepcopy(HEALTHY), "gpus": one})
    assert [(f["id"], f["severity"]) for f in found] == [("gpu_missing", "critical")]
    assert found[0]["evidence"] == "Takılı 2 karttan 1 tanesi çalışıyor."
    assert ids(gpus=one, gpu_slots=None) == {} and ids(gpus=None) == {}  # one of the two is unknown: no guess


def test_gpu():
    assert ids(gpus=[{"index": "0", "temp_c": 85.0}], gpu_slots=1) == {"gpu_hot:0": "warning"}


@pytest.mark.parametrize("slowed, expected", [(None, {}), (0.0, {}), (4.9, {}), (5.0, {"gpu_slowed:1": "warning"})])
def test_a_card_that_slows_itself_down_because_of_heat(slowed, expected):
    # Below the "too hot" limit: a card whose fans do not turn protects itself long before 85 degrees.
    card = {"index": "1", "temp_c": 72.0, "fan_pct": 100.0, "slowed_s": slowed}
    assert ids(gpus=[card], gpu_slots=1) == expected


def test_the_slowdown_finding_says_what_was_measured():
    evidence = lambda **card: judge({"gpus": [{"index": "1", "slowed_s": 18.4, **card}]})[0]["evidence"]
    assert evidence(temp_c=72.0, fan_pct=100.0) == \
        "Son bir saatte 18 saniye kendini yavaşlattı. Şu an 72 °C, fandan istenen hız %100."
    assert evidence(temp_c=None) == "Son bir saatte 18 saniye kendini yavaşlattı."


@pytest.mark.parametrize("codes, severity", [
    ([13], "warning"), ([31, 43], "warning"), ([39, 66, 137], "warning"), ([79], "critical"), ([13, 119], "critical"),
    ([48], "critical"), ([94], "critical"), ([121], "critical")])
def test_a_gpu_error_of_a_program_is_not_a_broken_card(codes, severity):
    found = judge({"gpu_errors": {"incidents": 2, "codes": codes, "last": "2026-12-14 16:07"}})
    assert [(f["id"], f["severity"]) for f in found] == [("gpu_error", severity)]
    assert all(str(code) in found[0]["evidence"] for code in codes)
    assert ("yeniden başlat; tekrarlarsa" in found[0]["advice"]) is (severity == "critical")


def test_a_card_that_is_down_while_the_manager_says_connected_names_its_driver_errors_once():
    errors = [{"driver": "ath_pci", "bus": "pci", "address": "0000:08:00.0", "count": 73, "last": "2026-12-21 22:09",
               "recent": True}]
    found = judge({**copy.deepcopy(HEALTHY), "links": [{**CARD, "up": False}], "driver_errors": errors})
    assert [f["id"] for f in found] == ["net_mismatch:wlp1s0"]
    assert "73 hata" in found[0]["evidence"] and found[0]["title"].startswith("Wi-Fi")


def test_a_card_the_owner_switched_off_is_not_a_problem():
    assert ids(links=[{**CARD, "up": False, "manager_state": "unavailable"}]) == {}


def test_driver_errors_alone_need_ten_and_a_recent_one():
    def errors(count, recent=True):
        return [{"driver": "ath_pci", "bus": "pci", "address": "0000:08:00.0", "count": count, "last": "x", "recent": recent}]
    assert ids(driver_errors=errors(50, recent=False)) == {}
    assert ids(driver_errors=errors(9)) == {}
    assert ids(driver_errors=errors(10)) == {"driver_errors:ath_pci": "warning"}


def test_network_down_and_names_not_resolving_are_two_things():
    assert ids(routing={"default_via": []}, names={"resolve": False}) == {"net_down": "critical"}
    assert ids(names={"resolve": False}) == {"dns_down": "critical"}


def test_a_disk_that_fails_to_read_or_write_is_a_finding():
    assert ids(disk_errors=1) == {"disk_errors": "warning"}


def test_containers_updates_and_clock():
    sick = [{"name": "db", "state": "running", "status": "Up 3 hours (unhealthy)"},
            {"name": "loop", "state": "restarting", "status": "Restarting (1) 5 seconds ago"}]
    assert ids(containers=sick) == {"container_bad:db": "warning", "container_bad:loop": "warning"}
    assert ids(updates={"packages": 6, "reboot_since": "2026-12-09"}) == {"reboot_required": "info", "updates": "info"}
    assert ids(clock={"synchronized": False}) == {"clock": "warning"}


def test_the_worst_comes_first():
    found = judge({**copy.deepcopy(HEALTHY), "updates": {"packages": 1, "reboot_since": None}, "clock": {"synchronized": True},
                   "gpu_errors": {"incidents": 1, "codes": [79], "last": "x"}, "failed_units": ["a.service"]})
    assert [f["severity"] for f in found] == ["critical", "warning", "info"]
