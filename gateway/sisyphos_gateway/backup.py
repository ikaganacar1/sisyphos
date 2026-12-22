"""Nightly copy of what Sisyphos cannot make again, and the way back (`sisyphos-backup`, root).

One archive holds everything. It is read back before it counts: every file against its hash, every database against
SQLite's own check. The archives hold private keys, so only root can read them. Standard library only.
"""

import argparse
import contextlib
import grp
import gzip
import hashlib
import io
import json
import os
import pwd
import re
import shutil
import sqlite3
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import traceback
import zlib
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path

TARGET = Path(os.getenv("SISYPHOS_BACKUP_DIR", "/mnt/2tb_ssd/sisyphos-backup"))
STATUS = Path("/var/lib/sisyphos-backup/status.json")
UNIT = "sisyphos-backup.service"
REPLACED = Path("/var/backups/sisyphos-restore")
OWNER_HOME = os.getenv("SISYPHOS_OWNER_HOME", "")
NAME = re.compile(r"sisyphos-(\d{8}T\d{6})\.tar\.gz")
MANIFEST = "manifest.json"
MAX_FILE = 256 * 1024 * 1024  # a plain file is read whole, so that it cannot change half way
SPARE = 5 * 1024 ** 3
DAYS, WEEKS, MONTHS = 14, 8, 12
TRIES = 40  # ten seconds for a database that somebody opens and closes all the time


class BackupError(Exception):
    """Message is Turkish and is shown to the owner."""


@dataclass(frozen=True)
class Source:
    part: str
    path: str
    database: bool = False


PARTS = {"gateway": ("sisyphos-gateway.service", "sisyphos-edge.service"), "panel": ("llama-swap-admin.service",),
         "router": ("llama-swap.service",), "phone-key": ()}


def sources(home: str = OWNER_HOME) -> tuple[Source, ...]:
    found = (Source("gateway", "/var/lib/sisyphos-gateway/gateway.sqlite", database=True),
             Source("gateway", "/var/lib/sisyphos-gateway/uploads"),
             Source("gateway", "/etc/sisyphos"),
             Source("panel", "/var/lib/llama-swap-admin/observations.sqlite", database=True),
             Source("panel", "/etc/systemd/system/llama-swap-admin.service"),
             Source("router", "/etc/llama-swap"),
             Source("router", "/var/lib/llama-swap/activity.sqlite", database=True),
             Source("router", "/etc/systemd/system/llama-swap.service"))
    return (*found, Source("phone-key", f"{home}/.config/sisyphos-android")) if home else found


# ---- taking a backup ----

def _names(info: os.stat_result) -> dict:
    def name(lookup, number: int) -> str:
        try:
            return lookup(number)[0]
        except KeyError:
            return str(number)
    return {"mode": stat.S_IMODE(info.st_mode), "owner": name(pwd.getpwuid, info.st_uid),
            "group": name(grp.getgrgid, info.st_gid)}


def _read(name: str, folder: int | None = None) -> tuple[bytes, os.stat_result]:
    """A regular file, never through a link: some of these folders belong to services, and a link put there must not
    bring another file into the archive."""
    handle = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC, dir_fd=folder)
    with os.fdopen(handle, "rb") as file:
        info = os.fstat(file.fileno())
        if not stat.S_ISREG(info.st_mode):
            raise BackupError(f"{name} düz bir dosya değil.")
        data = file.read(MAX_FILE + 1)
    if len(data) > MAX_FILE:
        raise BackupError(f"{name} yedek için çok büyük.")
    return data, info


class _Archive:
    def __init__(self, file):
        self.tar = tarfile.open(fileobj=file, mode="w:gz", compresslevel=6, format=tarfile.PAX_FORMAT)
        self.items: list[dict] = []

    def _add(self, name: str, data, size: int) -> None:
        info = tarfile.TarInfo(name)
        info.size, info.mode, info.mtime = size, 0o600, int(time.time())
        self.tar.addfile(info, data)

    def folder(self, path: str, info: os.stat_result) -> None:
        self.items.append({"path": path, "kind": "folder", **_names(info)})

    def file(self, path: str, data: bytes, info: os.stat_result) -> None:
        self._add("files" + path, io.BytesIO(data), len(data))
        self.items.append({"path": path, "kind": "file", "sha256": hashlib.sha256(data).hexdigest(), **_names(info)})

    def database(self, path: str, copy: Path, info: os.stat_result) -> None:
        with copy.open("rb") as file:
            digest = hashlib.file_digest(file, "sha256").hexdigest()
            file.seek(0)
            self._add("files" + path, file, copy.stat().st_size)
        self.items.append({"path": path, "kind": "database", "sha256": digest, **_names(info)})

    def close(self, wanted: list["Source"], missing: list[str]) -> None:
        manifest = json.dumps({"version": 1, "at": int(time.time()), "missing": missing, "items": self.items,
                               "sources": [asdict(s) for s in wanted if s.path not in missing]}).encode()
        self._add(MANIFEST, io.BytesIO(manifest), len(manifest))
        self.tar.close()


def _copy_database(path: Path, copy: Path) -> None:
    """A consistent copy while the service goes on, and nothing is written beside the original (a journal file owned by
    root would stop the service). SQLite's own online copy does it, except for a WAL database that nobody has open: its
    -shm file is gone and cannot be made in a folder we may only read."""
    for _ in range(TRIES):
        copy.unlink(missing_ok=True)
        try:
            with contextlib.closing(sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=30)) as live, \
                    contextlib.closing(sqlite3.connect(copy)) as new:
                live.backup(new)
            return
        except sqlite3.OperationalError as exc:
            reason = exc
            copy.unlink(missing_ok=True)
            if _copy_at_rest(path, copy):
                return
        time.sleep(0.25)  # somebody opened or closed it just now
    raise BackupError(f"{path} kopyalanamadı: {reason}") from reason


def _copy_at_rest(path: Path, copy: Path) -> bool:
    """Copy the file itself, which is only right while nobody uses the database. A writer first makes a -wal or -journal
    file and changes this one while that exists; one that came and went meanwhile leaves a new time on it."""
    def signs() -> tuple | None:
        if any(path.with_name(path.name + end).exists() for end in ("-wal", "-journal")):
            return None
        info = path.stat()
        # File times advance in steps of a few milliseconds: a change just now could still get the same one again.
        return None if time.time() - info.st_mtime < 0.2 else (info.st_ino, info.st_size, info.st_mtime_ns)

    before = signs()
    if before is None:
        return False
    handle = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
    with os.fdopen(handle, "rb") as source, copy.open("wb") as target:
        shutil.copyfileobj(source, target)
    return signs() == before


def _under(root: Path, path: str) -> Path:
    """`path` as it is on this machine; tests put a folder in front of it."""
    return root / path.lstrip("/")


def _tree(archive: _Archive, root: Path, path: str) -> None:
    top = str(_under(root, path))
    for folder, folders, files, handle in os.fwalk(top, follow_symlinks=False):
        folders.sort()
        inside = path + folder[len(top):]
        archive.folder(inside, os.fstat(handle))
        for name in sorted(files):
            if stat.S_ISREG(os.stat(name, dir_fd=handle, follow_symlinks=False).st_mode):
                archive.file(f"{inside}/{name}", *_read(name, handle))


def _collect(file, work: Path, root: Path, wanted) -> list[str]:
    archive, missing = _Archive(file), []
    for source in wanted:
        path = _under(root, source.path)
        if path.is_symlink() or not path.exists():
            missing.append(source.path)
        elif source.database:
            copy = work / "copy.sqlite"
            copy.unlink(missing_ok=True)
            _copy_database(path, copy)
            archive.database(source.path, copy, path.stat())
        elif path.is_dir():
            _tree(archive, root, source.path)
        else:
            archive.file(source.path, *_read(str(path)))
    archive.close(wanted, missing)
    return missing


def check(path: Path) -> dict:
    """Read an archive back completely. Returns its manifest, or raises BackupError."""
    seen, manifest = {}, None
    try:
        with tempfile.TemporaryDirectory(dir=path.parent, prefix=".check-") as work, gzip.open(path, "rb") as whole, \
                tarfile.open(fileobj=whole, mode="r:") as tar:
            for member in tar:
                data = tar.extractfile(member)
                if member.name == MANIFEST:
                    manifest = json.load(data)
                    continue
                target = Path(work) / str(len(seen))
                with target.open("wb") as out:
                    shutil.copyfileobj(data, out)
                with target.open("rb") as again:
                    seen[member.name.removeprefix("files")] = (target, hashlib.file_digest(again, "sha256").hexdigest())
            while whole.read(1024 * 1024):  # tar stops at its own end; gzip's checksum of everything comes after it
                pass
            if manifest is None:
                raise BackupError("Yedeğin içindekiler listesi yok.")
            wanted = {i["path"]: i for i in manifest["items"] if i["kind"] != "folder"}
            if set(wanted) != set(seen):
                raise BackupError("Yedekte eksik ya da fazla dosya var.")
            for name, item in wanted.items():
                target, digest = seen[name]
                if digest != item["sha256"]:
                    raise BackupError(f"Yedekteki {name} bozuk.")
                if item["kind"] == "database":
                    with contextlib.closing(sqlite3.connect(target)) as database:
                        if database.execute("PRAGMA integrity_check").fetchone() != ("ok",):
                            raise BackupError(f"Yedekteki {name} veritabanı bozuk.")
    except (OSError, EOFError, zlib.error, tarfile.TarError, sqlite3.Error, ValueError, KeyError, TypeError) as exc:
        raise BackupError(f"Yedek okunamadı: {exc}") from exc
    return manifest


def archives(target: Path) -> list[Path]:
    """Newest first; anything else in the folder is not ours and is never touched."""
    return sorted((p for p in target.iterdir() if NAME.fullmatch(p.name) and p.is_file()), reverse=True)


def _taken(path: Path) -> datetime:
    return datetime.strptime(NAME.fullmatch(path.name)[1], "%Y%m%dT%H%M%S")


def surplus(found: list[Path], now: datetime) -> list[Path]:
    """What may go: beyond the last days, one a week, then one a month."""
    keep, weeks, months = set(), {}, {}
    for path in sorted(found, reverse=True):
        taken = _taken(path)
        if (now - taken).days < DAYS:
            keep.add(path)
        else:
            weeks[taken.isocalendar()[:2]] = path  # the loop goes back in time: the oldest of a week stays
            months[(taken.year, taken.month)] = path
    keep.update(weeks[key] for key in sorted(weeks, reverse=True)[:WEEKS])
    keep.update(months[key] for key in sorted(months, reverse=True)[:MONTHS])
    return [path for path in found if path not in keep]


def _ready(target: Path, root: Path) -> None:
    info = target.lstat() if target.exists() else None
    if info is None or not stat.S_ISDIR(info.st_mode):
        raise BackupError(f"{target} klasörü yok; yedek diski bağlı olmayabilir.")
    if root == Path("/") and info.st_dev == os.stat("/").st_dev:
        raise BackupError("Yedek klasörü sistem diskinde; yedek diski bağlı değil.")
    if stat.S_IMODE(info.st_mode) & 0o077 or info.st_uid != os.geteuid():
        raise BackupError(f"{target} yalnız root'a açık olmalı.")


def take(target: Path = TARGET, root: Path = Path("/"), wanted=None, now: datetime | None = None) -> dict:
    """One backup, read back and in place, then the old ones thinned out."""
    now = now or datetime.now()
    _ready(target, root)
    newest = next(iter(archives(target)), None)
    if shutil.disk_usage(target).free < SPARE + 3 * (newest.stat().st_size if newest else 0):
        raise BackupError("Yedek diskinde yer kalmadı.")
    final = target / f"sisyphos-{now:%Y%m%dT%H%M%S}.tar.gz"
    with tempfile.TemporaryDirectory(dir=target, prefix=".work-") as work:
        partial = Path(work) / "archive"
        with partial.open("wb") as file:
            missing = _collect(file, Path(work), root, wanted if wanted is not None else sources())
            file.flush()
            os.fsync(file.fileno())
        check(partial)
        partial.chmod(0o600)
        partial.rename(final)
    folder = os.open(target, os.O_RDONLY)
    try:
        os.fsync(folder)  # the name must survive a power cut as well
    finally:
        os.close(folder)
    for old in surplus(archives(target), now):
        old.unlink()
    return {"file": final.name, "bytes": final.stat().st_size, "missing": missing, "kept": len(archives(target))}


def _write_status(status: dict, path: Path) -> None:
    fresh = path.with_suffix(".new")
    fresh.write_text(json.dumps(status, ensure_ascii=False))
    fresh.chmod(0o644)  # the doctor reads it; it names no secret
    fresh.replace(path)


def run(target: Path = TARGET, status_file: Path = STATUS, **options) -> dict:
    """take(), with what happened written down for the doctor, whatever happens."""
    try:
        last_good = json.loads(status_file.read_text()).get("good_at")
    except (OSError, ValueError, AttributeError):
        last_good = None
    at = int(time.time())
    try:
        status = {"at": at, "good_at": at, "error": None, **take(target, **options)}
    except Exception as exc:  # whatever it was: a backup that did not happen must be seen
        if not isinstance(exc, BackupError):
            traceback.print_exc()
        text = str(exc) if isinstance(exc, BackupError) else f"{type(exc).__name__}: {exc}"
        status = {"at": at, "good_at": last_good, "error": text, "missing": []}
    _write_status(status, status_file)
    return status


# ---- the way back ----

def _systemctl(*arguments: str) -> bool:
    return subprocess.run(["/usr/bin/systemctl", *arguments], stdin=subprocess.DEVNULL, check=False).returncode == 0


def _identity(item: dict) -> tuple[int, int]:
    """Names, because numbers differ between machines; a bare number (a container's user) had no name to begin with."""
    owner, group = item["owner"], item["group"]
    try:
        return (int(owner) if owner.isdigit() else pwd.getpwnam(owner).pw_uid,
                int(group) if group.isdigit() else grp.getgrnam(group).gr_gid)
    except KeyError as exc:
        raise BackupError(f"Bu makinede {item['owner']}:{item['group']} yok; önce kurulum betiklerini çalıştırın.") from exc


def devices(archive: Path) -> list[str]:
    """The phones that this backup would let in again."""
    with tempfile.TemporaryDirectory(dir=archive.parent, prefix=".check-") as work, tarfile.open(archive, "r:gz") as tar:
        try:
            data = tar.extractfile("files/var/lib/sisyphos-gateway/gateway.sqlite")
        except KeyError:
            return []
        copy = Path(work) / "gateway.sqlite"
        copy.write_bytes(data.read())
        with contextlib.closing(sqlite3.connect(copy)) as database:
            return [row[0] for row in database.execute("SELECT name FROM devices WHERE revoked_at IS NULL ORDER BY name")]


def restore(archive: Path, part: str, root: Path = Path("/"), replaced: Path = REPLACED,
            systemctl=_systemctl, own=os.chown, now: datetime | None = None) -> Path:
    """Put one part back. What is there now is moved aside, never deleted; if anything fails it comes back.
    Returns the folder that holds what was replaced."""
    manifest = check(archive)
    # What was missing when the backup was taken is not among them: what is there now stays.
    places = [Source(**s) for s in manifest["sources"] if s["part"] == part]
    items = [i for i in manifest["items"] if any(i["path"] == s.path or i["path"].startswith(s.path + "/") for s in places)]
    if not items:
        raise BackupError(f"Bu yedekte {part} bölümü yok.")
    owners = {i["path"]: _identity(i) for i in items}  # before anything is touched
    aside = replaced / f"{now or datetime.now():%Y%m%dT%H%M%S}-{part}"
    aside.mkdir(parents=True, mode=0o700)
    stopped = [unit for unit in PARTS[part] if systemctl("is-active", "--quiet", unit)]
    moved: list[tuple[Path, Path]] = []
    created: list[Path] = []
    try:
        for unit in stopped:
            systemctl("stop", unit)
        for source in places:
            for path in ([source.path + end for end in ("", "-wal", "-shm", "-journal")] if source.database else [source.path]):
                live = _under(root, path)
                if live.is_symlink() or live.exists():
                    kept = aside / path.lstrip("/")
                    kept.parent.mkdir(parents=True, exist_ok=True)
                    shutil.move(live, kept)
                    moved.append((live, kept))
            created.append(_under(root, source.path))
        with tarfile.open(archive, "r:gz") as tar:
            for item in items:  # folders come before what is in them
                live = _under(root, item["path"])
                if item["kind"] == "folder":
                    live.mkdir()
                else:
                    with tar.extractfile("files" + item["path"]) as data, live.open("xb") as out:
                        shutil.copyfileobj(data, out)
                live.chmod(item["mode"])
                own(live, *owners[item["path"]])
    except BaseException:
        for path in created:
            shutil.rmtree(path, ignore_errors=True) if path.is_dir() else path.unlink(missing_ok=True)
        for live, kept in reversed(moved):
            shutil.move(kept, live)
        raise
    finally:
        if part in ("panel", "router"):
            systemctl("daemon-reload")
        for unit in stopped:
            systemctl("start", unit)
    return aside


# ---- the command ----

def _size(count: int) -> str:
    return f"{count / 1024 ** 2:.1f} MB".replace(".", ",")


def _chosen(target: Path, name: str | None) -> Path:
    found = archives(target)
    if not found:
        raise BackupError("Henüz yedek yok.")
    if name is None:
        return found[0]
    path = next((p for p in found if name in (p.name, NAME.fullmatch(p.name)[1])), None)
    if path is None:
        raise BackupError(f"{name} adlı yedek yok; `sisyphos-backup list` hepsini gösterir.")
    return path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="sisyphos-backup", description="Sisyphos'un gecelik yedeği.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("now", help="şimdi yedek al")
    commands.add_parser("run", help=argparse.SUPPRESS)  # what the service runs
    commands.add_parser("list", help="yedekleri göster")
    commands.add_parser("check", help="bir yedeği baştan sona oku").add_argument("name", nargs="?", help="boşsa en yenisi")
    back = commands.add_parser("restore", help="bir bölümü yedekten geri koy")
    back.add_argument("name")
    back.add_argument("part", choices=list(PARTS))
    options = parser.parse_args(argv)
    if os.geteuid() != 0:
        print("sisyphos-backup root ister: sudo sisyphos-backup ...", file=sys.stderr)
        return 1
    os.umask(0o077)
    try:
        if options.command in ("now", "run"):
            if options.command == "run":
                status = run()
            else:  # in the service, with its sandbox and its settings, also when a person asks
                asked = int(time.time())
                _systemctl("start", UNIT)
                status = json.loads(STATUS.read_text())
                if status["at"] < asked:
                    raise BackupError(f"{UNIT} çalışmadı; `systemctl status {UNIT}` nedenini gösterir.")
            if status["error"]:
                raise BackupError(status["error"])
            print(f"Yedek alındı ve okundu: {status['file']} ({_size(status['bytes'])}). Saklanan: {status['kept']}.")
            for path in status["missing"]:
                print(f"Bulunamadı: {path}")
        elif options.command == "list":
            for path in archives(TARGET):
                print(f"{NAME.fullmatch(path.name)[1]}  {_taken(path):%d.%m.%Y %H:%M}  {_size(path.stat().st_size)}")
        elif options.command == "check":
            path = _chosen(TARGET, options.name)
            print(f"{path.name} sağlam: {sum(i['kind'] != 'folder' for i in check(path)['items'])} dosya okundu.")
        else:
            path = _chosen(TARGET, options.name)
            check(path)
            print(f"{path.name} sağlam. '{options.part}' bölümü bugünkünün yerine geçecek; bugünkü dosyalar "
                  f"{REPLACED} altına taşınacak. Yedekten sonra yazılanlar geri gelmez.")
            if options.part == "gateway":
                print("Yeniden girebilecek telefonlar:", ", ".join(devices(path)) or "yok")
            print("Devam etmek için evet yazın:", end=" ", flush=True)
            if sys.stdin.readline().strip() != "evet":
                print("Hiçbir şey değişmedi.")
                return 1
            print("Geri kondu. Önceki dosyalar:", restore(path, options.part))
    except (BackupError, OSError, ValueError, sqlite3.Error, tarfile.TarError) as exc:
        print(f"sisyphos-backup: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
