"""The nightly backup: taken, read back, thinned out and put back, all inside a throwaway root."""

import json
import os
import sqlite3
import tarfile
from datetime import datetime, timedelta
from pathlib import Path

import pytest

from sisyphos_gateway import backup
from sisyphos_gateway.backup import BackupError, Source

GATEWAY = "/var/lib/sisyphos-gateway/gateway.sqlite"
NOW = datetime(2026, 12, 23, 4, 30)
WANTED = backup.sources("/home/owner")


def database(path: Path, rows, wal: bool = False):
    path.parent.mkdir(parents=True, exist_ok=True)
    connection = sqlite3.connect(path)
    if wal:
        connection.execute("PRAGMA journal_mode = WAL")
    connection.execute("CREATE TABLE IF NOT EXISTS devices (name TEXT, revoked_at TEXT)")
    connection.executemany("INSERT INTO devices VALUES (?, ?)", rows)
    connection.commit()
    return connection


def write(path: Path, data: bytes, mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    path.chmod(mode)


@pytest.fixture
def machine(tmp_path):
    root = tmp_path / "root"
    open_ones = [database(root / GATEWAY[1:], [("telefon", None), ("eski", "2026")]),
                 database(root / "var/lib/llama-swap-admin/observations.sqlite", [("panel", None)]),
                 database(root / "var/lib/llama-swap/activity.sqlite", [("router", None)], wal=True)]
    write(root / "var/lib/sisyphos-gateway/uploads/A.jpg", b"photo")
    (root / "var/lib/sisyphos-gateway/uploads/empty").mkdir()
    write(root / "etc/sisyphos/pki/device-ca.key", b"PRIVATE")
    write(root / "etc/sisyphos/host.env", b"PUBLIC_IP=203.0.113.7\n")
    write(root / "etc/systemd/system/llama-swap-admin.service", b"[Service]\n", 0o644)
    write(root / "etc/systemd/system/llama-swap.service", b"[Service]\n", 0o644)
    write(root / "etc/llama-swap/config.yaml", b"models: {}\n", 0o640)
    write(root / "home/owner/.config/sisyphos-android/release.jks", b"KEYSTORE")
    target = tmp_path / "disk"
    target.mkdir(mode=0o700)
    yield root, target
    for connection in open_ones:
        connection.close()


def take(machine, now=NOW, **options):
    root, target = machine
    status = backup.take(target, root=root, now=now, **{"wanted": WANTED, **options})
    return target / status["file"], status


def names(archive: Path) -> set[str]:
    with tarfile.open(archive) as tar:
        return set(tar.getnames())


def rows(path: Path):
    connection = sqlite3.connect(path)
    try:
        return connection.execute("SELECT name FROM devices").fetchall()
    finally:
        connection.close()


def test_everything_that_cannot_be_made_again_is_in_one_private_file(machine):
    archive, status = take(machine)
    assert archive.name == "sisyphos-20261223T043000.tar.gz" and archive.stat().st_mode & 0o777 == 0o600
    assert status["missing"] == [] and status["kept"] == 1
    assert {"files" + GATEWAY, "files/var/lib/sisyphos-gateway/uploads/A.jpg", "files/etc/sisyphos/pki/device-ca.key",
            "files/etc/llama-swap/config.yaml", "files/home/owner/.config/sisyphos-android/release.jks",
            "manifest.json"} <= names(archive)
    assert [p.name for p in machine[1].iterdir()] == [archive.name]  # no working files left


def test_a_database_in_use_is_copied_whole_and_nothing_is_written_beside_it(machine):
    root, _ = machine
    live = root / "var/lib/llama-swap/activity.sqlite"  # WAL: the newest rows are not in the main file yet
    before = sorted(p.name for p in live.parent.iterdir())
    archive, _ = take(machine)
    with tarfile.open(archive) as tar:
        copy = machine[1].parent / "copy.sqlite"
        copy.write_bytes(tar.extractfile("files/var/lib/llama-swap/activity.sqlite").read())
    assert rows(copy) == [("router",)] and sorted(p.name for p in live.parent.iterdir()) == before


@pytest.fixture
def resting(tmp_path):
    """The panel's kind of database: WAL, and nobody has it open, so its -wal and -shm files are gone. In a folder that
    cannot be written (the service's sandbox) SQLite then cannot open it at all."""
    folder = tmp_path / "resting"
    path = folder / "observations.sqlite"
    database(path, [("panel", None)], wal=True).close()
    assert [p.name for p in folder.iterdir()] == ["observations.sqlite"]
    os.utime(path, (1, 1))
    folder.chmod(0o555)
    yield path
    folder.chmod(0o755)


@pytest.mark.skipif(os.geteuid() == 0, reason="root may write everywhere")
def test_a_database_that_nobody_has_open_is_copied_from_a_folder_that_cannot_be_written(resting, tmp_path):
    with pytest.raises(sqlite3.OperationalError):
        sqlite3.connect(f"file:{resting}?mode=ro", uri=True).execute("SELECT * FROM devices")
    backup._copy_database(resting, tmp_path / "copy.sqlite")
    assert rows(tmp_path / "copy.sqlite") == [("panel",)]


@pytest.mark.skipif(os.geteuid() == 0, reason="root may write everywhere")
def test_a_resting_database_that_changes_under_the_copy_is_copied_again(resting, tmp_path, monkeypatch):
    real, copies = backup.shutil.copyfileobj, []

    def disturbed(source, target, *rest):
        real(source, target, *rest)
        copies.append(1)
        if len(copies) == 1:
            os.utime(resting, (2, 2))  # somebody opened, wrote and closed it meanwhile
        elif len(copies) == 2:
            resting.parent.chmod(0o755)
            (resting.parent / "observations.sqlite-wal").touch()  # somebody has it open now
    monkeypatch.setattr(backup.shutil, "copyfileobj", disturbed)
    monkeypatch.setattr(backup.time, "sleep", lambda s: ((resting.parent / "observations.sqlite-wal").unlink(missing_ok=True),
                                                         resting.parent.chmod(0o555)))
    backup._copy_database(resting, tmp_path / "copy.sqlite")
    assert len(copies) == 3 and rows(tmp_path / "copy.sqlite") == [("panel",)]


@pytest.mark.skipif(os.geteuid() == 0, reason="root may write everywhere")
def test_a_database_that_never_holds_still_is_an_error_not_a_guess(resting, tmp_path, monkeypatch):
    monkeypatch.setattr(backup.time, "sleep", lambda s: None)
    monkeypatch.setattr(backup, "_copy_at_rest", lambda *a: False)
    with pytest.raises(BackupError, match="observations.sqlite"):
        backup._copy_database(resting, tmp_path / "copy.sqlite")


def test_a_link_never_brings_another_file_in(machine):
    root, _ = machine
    write(root / "etc/shadow", b"SECRET-HASH")
    (root / "var/lib/sisyphos-gateway/uploads/B.jpg").symlink_to(root / "etc/shadow")
    (root / "var/lib/sisyphos-gateway/uploads/dir").symlink_to(root / "etc")
    os.mkfifo(root / "var/lib/sisyphos-gateway/uploads/pipe")
    archive, _ = take(machine)
    assert not [n for n in names(archive) if "B.jpg" in n or "pipe" in n or "uploads/dir" in n]
    (root / "etc/llama-swap/config.yaml").unlink()
    (root / "etc/llama-swap").rmdir()
    (root / "etc/llama-swap").symlink_to(root / "etc/sisyphos")
    assert take(machine, NOW + timedelta(seconds=1))[1]["missing"] == ["/etc/llama-swap"]


def test_a_file_that_turns_into_a_link_before_it_is_opened_is_not_followed(tmp_path):
    write(tmp_path / "secret", b"x")
    (tmp_path / "photo").symlink_to(tmp_path / "secret")
    with pytest.raises(OSError):
        backup._read(str(tmp_path / "photo"))


def test_what_is_missing_is_named_and_the_rest_is_kept(machine):
    (machine[0] / "home/owner/.config/sisyphos-android/release.jks").unlink()
    (machine[0] / "home/owner/.config/sisyphos-android").rmdir()
    archive, status = take(machine)
    assert status["missing"] == ["/home/owner/.config/sisyphos-android"] and "files" + GATEWAY in names(archive)


def test_a_damaged_archive_is_recognised_wherever_the_damage_is(machine):
    archive, _ = take(machine)
    data = archive.read_bytes()
    spoiled = [data[:len(data) // 2], data[:-1], b""]
    spoiled += [data[:n] + bytes([data[n] ^ 0x55]) + data[n + 1:] for n in range(20, len(data), max(1, len(data) // 60))]
    for number, bad in enumerate(spoiled):
        archive.write_bytes(bad)
        with pytest.raises(BackupError):
            backup.check(archive)
            raise AssertionError(f"damage {number} was not noticed")
    archive.write_bytes(data)
    assert backup.check(archive)["missing"] == []


def test_an_unforeseen_error_is_written_down_too(machine, tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(backup, "take", lambda *a, **k: 1 / 0)
    assert "ZeroDivisionError" in backup.run(machine[1], tmp_path / "s.json")["error"]
    assert json.loads((tmp_path / "s.json").read_text())["good_at"] is None and "Traceback" in capsys.readouterr().err


def test_a_damaged_database_does_not_count_as_a_backup(machine, monkeypatch):
    def broken(path, copy):
        copy.write_bytes(b"SQLite format 3\0" + b"\1" * 5000)
    monkeypatch.setattr(backup, "_copy_database", broken)
    with pytest.raises(BackupError):
        take(machine)
    assert list(machine[1].iterdir()) == []


def test_old_backups_are_thinned_out_and_other_files_are_left_alone(machine):
    target = machine[1]
    (target / "notlar.txt").write_text("benim")
    for day in range(1, 400):
        (target / f"sisyphos-{NOW - timedelta(days=day):%Y%m%dT%H%M%S}.tar.gz").touch()
    _, status = take(machine)
    ages = [(NOW - backup._taken(p)).days for p in backup.archives(target)]
    assert ages[:14] == list(range(14)) and (target / "notlar.txt").exists()
    assert 20 <= status["kept"] <= 14 + backup.WEEKS + backup.MONTHS
    assert max(ages) > 300  # one from about a year ago is still there
    survivors = backup.archives(target)
    assert backup.surplus(survivors, NOW) == []  # thinning out twice takes nothing more


def test_a_failed_backup_deletes_nothing(machine, monkeypatch):
    for day in range(1, 60):
        (machine[1] / f"sisyphos-{NOW - timedelta(days=day):%Y%m%dT%H%M%S}.tar.gz").touch()
    before = backup.archives(machine[1])
    assert backup.surplus(before, NOW)  # some would go after a good backup
    monkeypatch.setattr(backup, "check", lambda path: (_ for _ in ()).throw(BackupError("bozuk")))
    with pytest.raises(BackupError):
        take(machine)
    assert backup.archives(machine[1]) == before


def test_the_disk_must_be_there_private_and_have_room(machine, monkeypatch, tmp_path):
    root, target = machine
    with pytest.raises(BackupError, match="bağlı olmayabilir"):
        backup.take(tmp_path / "none", root=root, wanted=WANTED)
    monkeypatch.setattr(backup.os, "stat", lambda path, *a, **k: target.lstat() if path == "/" else os.lstat(path))
    with pytest.raises(BackupError, match="sistem diskinde"):
        backup._ready(target, Path("/"))
    monkeypatch.undo()
    target.chmod(0o755)
    with pytest.raises(BackupError, match="yalnız root"):
        take(machine)
    target.chmod(0o700)
    monkeypatch.setattr(backup.shutil, "disk_usage", lambda path: type("U", (), {"free": 1024 ** 3}))
    with pytest.raises(BackupError, match="yer kalmadı"):
        take(machine)


def test_the_status_says_what_happened_and_remembers_the_last_good_one(machine, tmp_path):
    root, target = machine
    file = tmp_path / "status.json"
    good = backup.run(target, file, root=root, wanted=WANTED)
    assert good["error"] is None and json.loads(file.read_text()) == good and file.stat().st_mode & 0o777 == 0o644
    target.chmod(0o755)
    bad = backup.run(target, file, root=root, wanted=WANTED)
    assert "yalnız root" in bad["error"] and bad["good_at"] == good["good_at"]


class Systemd:
    def __init__(self, active):
        self.active, self.calls = set(active), []

    def __call__(self, verb, *rest):
        self.calls.append((verb, *rest))
        return rest[-1] in self.active if verb == "is-active" else True


def restore(machine, archive, part, tmp_path, systemd=None, **options):
    return backup.restore(archive, part, root=machine[0], replaced=tmp_path / "aside",
                          systemctl=systemd or Systemd([]), own=lambda *a: None, now=NOW, **options)


def test_a_part_comes_back_and_what_was_there_is_moved_aside(machine, tmp_path):
    root, _ = machine
    archive, _ = take(machine)
    (root / "etc/sisyphos/pki/device-ca.key").write_bytes(b"NEWER")
    write(root / "etc/sisyphos/extra", b"added later")
    write(root / "var/lib/sisyphos-gateway/gateway.sqlite-journal", b"stale")
    write(root / "etc/llama-swap/config.yaml", b"changed\n")
    systemd = Systemd(["sisyphos-gateway.service"])
    aside = restore(machine, archive, "gateway", tmp_path, systemd)
    key = root / "etc/sisyphos/pki/device-ca.key"
    assert key.read_bytes() == b"PRIVATE" and key.stat().st_mode & 0o777 == 0o600
    assert not (root / "etc/sisyphos/extra").exists() and (aside / "etc/sisyphos/extra").read_bytes() == b"added later"
    assert not (root / "var/lib/sisyphos-gateway/gateway.sqlite-journal").exists()  # it belongs to the replaced database
    assert (root / "var/lib/sisyphos-gateway/uploads/empty").is_dir()
    assert rows(root / GATEWAY[1:]) == [("telefon",), ("eski",)]
    assert (root / "etc/llama-swap/config.yaml").read_bytes() == b"changed\n"  # another part
    assert systemd.calls == [("is-active", "--quiet", "sisyphos-gateway.service"), ("is-active", "--quiet", "sisyphos-edge.service"),
                             ("stop", "sisyphos-gateway.service"), ("start", "sisyphos-gateway.service")]


def test_a_restore_that_fails_leaves_everything_as_it_was(machine, tmp_path):
    root, _ = machine
    archive, _ = take(machine)
    (root / "etc/sisyphos/host.env").write_bytes(b"TODAY\n")
    systemd = Systemd(["sisyphos-gateway.service"])

    def refuse(path, *_):
        if str(path).endswith("host.env"):
            raise PermissionError("no")
    with pytest.raises(PermissionError):
        backup.restore(archive, "gateway", root=root, replaced=tmp_path / "aside", systemctl=systemd, own=refuse, now=NOW)
    assert (root / "etc/sisyphos/host.env").read_bytes() == b"TODAY\n"
    assert rows(root / GATEWAY[1:]) and (root / "var/lib/sisyphos-gateway/uploads/A.jpg").exists()
    assert systemd.calls[-1] == ("start", "sisyphos-gateway.service")


def test_a_damaged_archive_stops_no_service(machine, tmp_path):
    archive, _ = take(machine)
    archive.write_bytes(archive.read_bytes()[:-200])
    systemd = Systemd(["sisyphos-gateway.service"])
    with pytest.raises(BackupError):
        restore(machine, archive, "gateway", tmp_path, systemd)
    assert systemd.calls == []


def test_an_unknown_owner_is_told_before_anything_is_touched(machine, tmp_path, monkeypatch):
    archive, _ = take(machine)
    monkeypatch.setattr(backup.pwd, "getpwnam", lambda name: (_ for _ in ()).throw(KeyError(name)))
    with pytest.raises(BackupError, match="kurulum betiklerini"):
        restore(machine, archive, "gateway", tmp_path)
    assert (machine[0] / GATEWAY[1:]).exists() and not (tmp_path / "aside").exists()


def test_an_owner_that_is_only_a_number_here_comes_back_as_that_number(machine, tmp_path, monkeypatch):
    """The SearXNG container's group has no name on the host: its files carry a bare number."""
    real = backup.grp.getgrgid
    monkeypatch.setattr(backup.grp, "getgrgid", lambda number: (_ for _ in ()).throw(KeyError(number)))
    archive, _ = take(machine)
    monkeypatch.setattr(backup.grp, "getgrgid", real)
    given = []
    backup.restore(archive, "gateway", root=machine[0], replaced=tmp_path / "aside", systemctl=Systemd([]),
                   own=lambda path, uid, gid: given.append((uid, gid)), now=NOW)
    assert set(given) == {(os.getuid(), os.getgid())}


def test_what_was_missing_in_the_backup_is_not_taken_away(machine, tmp_path):
    root, _ = machine
    (root / "etc/systemd/system/llama-swap.service").unlink()
    archive, _ = take(machine)
    write(root / "etc/systemd/system/llama-swap.service", b"new\n")
    restore(machine, archive, "router", tmp_path)
    assert (root / "etc/systemd/system/llama-swap.service").read_bytes() == b"new\n"


def test_the_phones_a_backup_lets_in_again_are_known(machine):
    assert backup.devices(take(machine)[0]) == ["telefon"]


def test_asking_for_a_backup_now_uses_the_service_and_notices_when_it_did_not_run(tmp_path, monkeypatch, capsys):
    status = tmp_path / "status.json"
    monkeypatch.setattr(backup, "STATUS", status)
    monkeypatch.setattr(backup.os, "geteuid", lambda: 0)
    monkeypatch.setattr(backup.os, "umask", lambda mask: 0)
    asked = []

    def systemctl(*words):
        asked.append(words)
        status.write_text(json.dumps({"at": 9e9, "error": None, "file": "f", "bytes": 1024 ** 2 * 3, "missing": ["/etc/x"], "kept": 2}))
        return True
    monkeypatch.setattr(backup, "_systemctl", systemctl)
    assert backup.main(["now"]) == 0 and asked == [("start", "sisyphos-backup.service")]
    out = capsys.readouterr().out
    assert "f (3,0 MB)" in out and "Bulunamadı: /etc/x" in out
    monkeypatch.setattr(backup, "_systemctl", lambda *words: False)
    status.write_text(json.dumps({"at": 5, "error": None}))
    assert backup.main(["now"]) == 1 and "çalışmadı" in capsys.readouterr().err


def test_the_command_needs_root(capsys, monkeypatch):
    monkeypatch.setattr(backup.os, "geteuid", lambda: 1000)
    assert backup.main(["list"]) == 1 and "sudo" in capsys.readouterr().err


def test_every_part_has_sources_and_every_source_a_part():
    assert {s.part for s in WANTED} == set(backup.PARTS)
    assert not [s for s in backup.sources("") if s.part == "phone-key"]  # without a known owner nothing is guessed
    assert Source("gateway", "/etc/sisyphos") in WANTED
