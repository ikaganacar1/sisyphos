#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

if [[ $EUID != 0 || $# != 1 ]]; then
    echo "Usage: sudo $0 /absolute/path/to/verified-vllm.json" >&2
    exit 2
fi
source_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
verified="$(realpath -- "$1")"
[[ -s "$verified" && $(uname -m) == x86_64 ]]
for path in /usr/local/bin/llama-swap /etc/llama-swap /opt/llama-swap-admin \
    /etc/systemd/system/llama-swap{,-admin}.service \
    /etc/polkit-1/rules.d/49-llama-swap-admin.rules; do
    if [[ -e "$path" || -L "$path" ]]; then
        echo "Existing installation path: $path" >&2
        exit 1
    fi
done
exec 9>/run/lock/llama-swap-migration.lock
flock -n 9
systemctl cat llama.service
systemctl is-active --quiet llama.service
old_enabled="$(systemctl is-enabled llama.service || true)"
bridge_socket=llama-swap-lan-bridge.socket
bridge_service=llama-swap-lan-bridge.service
bridge_running=0
if [[ "$(systemctl show -p FragmentPath --value "$bridge_socket")" == "/run/systemd/system/$bridge_socket" ]] &&
    systemctl is-active --quiet "$bridge_socket"; then
    bridge_running=1
fi
ss -ltnp '( sport = :11345 or sport = :11435 )'
listeners="$(ss -H -ltn 'sport = :11345' | awk '{print $4}')"
if [[ -n "$listeners" ]] && { (( ! bridge_running )) || [[ "$listeners" != 10.10.10.10:11345 ]]; }; then
    echo "Port 11345 is in use by another listener." >&2
    exit 1
fi

stage="$(mktemp -d)"
created=0   # this run began installing: every path in the list above did not exist before
changed=0
committed=0
bridge_stopped=0
finish() {
    local result=$?
    trap '' INT TERM HUP  # nothing may interrupt the restore below
    if (( changed && ! committed )); then
        echo "Cutover failed. Restoring llama.service." >&2 || true  # a dead terminal must not stop the restore
        systemctl disable --now llama-swap-admin.service llama-swap.service || true
        if [[ "$old_enabled" == enabled ]]; then
            systemctl enable llama.service || true
        fi
        systemctl start llama.service || true
        systemctl is-active llama.service || true
    fi
    if (( bridge_stopped && ! committed )); then
        systemctl start "$bridge_socket" || true
    fi
    if (( created && ! changed && result != 0 )); then
        # A failure before the cutover: remove what this run installed, so the script can run again.
        echo "Failed before the cutover. Removing the files this run installed so that it can be run again." >&2 || true
        rm -rf -- /usr/local/bin/llama-swap /etc/llama-swap /opt/llama-swap-admin \
            /etc/systemd/system/llama-swap.service /etc/systemd/system/llama-swap-admin.service \
            /etc/polkit-1/rules.d/49-llama-swap-admin.rules
        systemctl daemon-reload || true
    fi
    rm -r -- "$stage"
    exit "$result"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP  # a dropped terminal ends the run through finish

mkdir -p -m 700 "/var/backups/llama-swap"
backup="$(mktemp -d "/var/backups/llama-swap/$(date +%Y%m%d-%H%M%S)-XXXXXX")"
cp -a /etc/llama/models.ini /etc/systemd/system/llama.service \
    /etc/systemd/system/llama.service.d "$backup/"
cmp /etc/llama/models.ini "$backup/models.ini"
cmp /etc/systemd/system/llama.service "$backup/llama.service"
diff -r /etc/systemd/system/llama.service.d "$backup/llama.service.d"
echo "Legacy backup: $backup"

curl -fsS --max-time 15 http://127.0.0.1:11435/v1/models > "$stage/legacy-models.json"
curl -fsSL --retry 3 https://api.github.com/repos/mostlygeek/llama-swap/releases/latest > "$stage/release.json"
/usr/bin/python3 - "$stage" <<'PY'
import hashlib
import json
import pathlib
import re
import sys
import tarfile
import urllib.request

stage = pathlib.Path(sys.argv[1])
release = json.loads((stage / "release.json").read_text())
tag = release["tag_name"]
if not re.fullmatch(r"v[0-9]+", tag) or int(tag[1:]) < 277:
    raise SystemExit(f"Unexpected llama-swap release: {tag}")
[asset] = [item for item in release["assets"] if item["name"].endswith("_linux_amd64.tar.gz")]
url = asset["browser_download_url"]
if not url.startswith("https://github.com/mostlygeek/llama-swap/releases/download/"):
    raise SystemExit("Unexpected GitHub asset URL.")
archive = stage / "llama-swap.tar.gz"
with urllib.request.urlopen(url, timeout=60) as response, archive.open("wb") as dest:
    while chunk := response.read(2**20):
        dest.write(chunk)
with archive.open("rb") as source:
    digest = "sha256:" + hashlib.file_digest(source, "sha256").hexdigest()
if not asset.get("digest") or digest != asset["digest"]:
    raise SystemExit("The Linux amd64 asset failed GitHub SHA-256 verification.")
with tarfile.open(archive, "r:gz") as contents:
    [binary] = [member for member in contents if member.isfile()
                and pathlib.PurePosixPath(member.name).name == "llama-swap"]
    with contents.extractfile(binary) as source:
        (stage / "llama-swap").write_bytes(source.read())
print(f"Verified llama-swap {tag} {digest}")
PY

# Build the config before touching the running service.
/usr/bin/python3 -m venv "$stage/venv"
"$stage/venv/bin/pip" install --disable-pip-version-check -r "$source_dir/admin/requirements.txt"
"$stage/venv/bin/python" -B "$source_dir/generate.py" \
    --live-models "$stage/legacy-models.json" --verified-vllm "$verified" > "$stage/config.yaml"

if ! getent passwd llama-swap-admin >/dev/null; then
    useradd --system --user-group --home-dir /nonexistent --shell /usr/sbin/nologin llama-swap-admin
fi
# The panel's unit names this group; the doctor itself comes later, with the gateway.
getent group sisyphos-doctor >/dev/null || groupadd --system sisyphos-doctor
created=1
install -m 0755 "$stage/llama-swap" /usr/local/bin/llama-swap
install -d -g llama-swap-admin -m 2770 /etc/llama-swap /etc/llama-swap/backups
install -g llama-swap-admin -m 0640 "$stage/config.yaml" /etc/llama-swap/config.yaml
install -d -o ika -g ika -m 0750 /var/lib/llama-swap
install -d -o llama-swap-admin -g llama-swap-admin -m 0755 /mnt/2tb_ssd/gguf_models/huggingface
runuser -u ika -g llama-swap-admin -- /usr/local/bin/llama-swap -config /etc/llama-swap/config.yaml -validate
install -d -m 0755 /opt/llama-swap-admin
install -m 0644 "$source_dir/admin/"{app.py,loading.py,configuration.py,backend-options.json,telemetry.py,history.py,downloads.py,health.py,index.html,app.js,lab.js,history.js,chat.js,health.js,markdown-it.min.js,markdown-it.LICENSE,style.css,requirements.txt} /opt/llama-swap-admin/
(
    umask 022
    /usr/bin/python3 -m venv /opt/llama-swap-admin/venv
    /opt/llama-swap-admin/venv/bin/pip install --disable-pip-version-check -r /opt/llama-swap-admin/requirements.txt
)
install -m 0644 "$source_dir/"llama-swap{,-admin}.service /etc/systemd/system/
install -m 0644 "$source_dir/49-llama-swap-admin.rules" /etc/polkit-1/rules.d/
systemd-analyze verify /etc/systemd/system/llama-swap{,-admin}.service
systemctl daemon-reload

if (( bridge_running )); then
    bridge_stopped=1
    systemctl stop "$bridge_socket" "$bridge_service"
fi
if [[ -n "$(ss -H -ltn 'sport = :11345')" ]]; then
    echo "Port 11345 is still in use after stopping the LAN bridge." >&2
    exit 1
fi
changed=1
systemctl disable --now llama.service
systemctl start llama-swap.service llama-swap-admin.service
curl -fsS --retry 8 --retry-connrefused --max-time 10 http://127.0.0.1:11345/health
runuser -u ika -- /usr/bin/python3 -B "$source_dir/verify_router.py" < "$stage/legacy-models.json"
curl -fsS --retry 8 --retry-connrefused --max-time 10 http://127.0.0.1:11435/api/config > /dev/null
curl -fsS http://127.0.0.1:11435/v1/models > /dev/null
systemctl enable llama-swap.service llama-swap-admin.service
systemctl is-active llama-swap.service llama-swap-admin.service
committed=1
if (( bridge_stopped )); then
    rm -f -- "/run/systemd/system/$bridge_socket" "/run/systemd/system/$bridge_service"
    systemctl daemon-reload
fi
echo "Sisyphos panel ready on port 11435."
