#!/usr/bin/env bash
# Update the admin panel in /opt/llama-swap-admin to a commit (the first installation is install.sh):
#   sudo deploy/install-panel.sh <full 40-character commit sha>
#
# Same trust model as install-gateway.sh: root never runs git or Python inside the checkout, installs exactly the
# named commit exported by the checkout's owner with `git archive`, refuses links or special files in the export and
# refuses to run if it differs from the committed copy of itself. The python files are only parsed, never run, before
# the panel restarts.
# - The files and the unit file being replaced are kept in /var/backups/llama-swap/panel-previous.
# - The venv is left alone unless admin/requirements.txt changed; then pip installs the new pins into it.
# - The panel is restarted and probed on http://127.0.0.1:11435/api/status. If anything fails after the files were
#   replaced, or the probe gets no answer, the old files, unit and pins are put back and probed again.
# - It never touches /etc/llama-swap, the panel's state (the observations database, downloads), llama-swap or its
#   service. The unit's LLAMA_ADMIN_PANEL_HOSTS line is kept as installed: the repository only holds placeholders.
set -euo pipefail
umask 022

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/$(basename "${BASH_SOURCE[0]}")"
REPO="$(dirname "$(dirname "$SCRIPT")")"
cd /

PANEL=/opt/llama-swap-admin
UNIT=/etc/systemd/system/llama-swap-admin.service
BACKUP=/var/backups/llama-swap/panel-previous
LOCK=/run/sisyphos-panel-install.lock
PROBE_URL=http://127.0.0.1:11435/api/status
PROBE_SECONDS=30
PROBE_SLEEP=1
SRC=""
TOUCHED=false  # the panel's files were replaced and the update has not succeeded yet
REQS_CHANGED=false
INSTALLED=()   # base names written into $PANEL by this run

step() { printf '\n== %s\n' "$*"; }
die() { printf 'install-panel: %s\n' "$*" >&2; exit 1; }

as_owner() {  # run a command as the checkout's owner with a clean environment: never as root inside the checkout
    runuser -u "$OWNER" -- env -i PATH=/usr/bin:/bin LC_ALL=C.UTF-8 GIT_NO_REPLACE_OBJECTS=1 "$@"
}

probe_panel() {  # any 2xx from /api/status; gives up after PROBE_SECONDS
    local deadline=$((SECONDS + PROBE_SECONDS))
    while ((SECONDS < deadline)); do
        if curl -fsS -o /dev/null --connect-timeout 2 --max-time 5 "$PROBE_URL" 2>/dev/null; then return 0; fi
        sleep "$PROBE_SLEEP"
    done
    return 1
}

top_files() {  # regular files directly in $1, one base name per line (no directories: venv, tests)
    local path
    for path in "$1"/*; do
        if [[ -f $path && ! -L $path ]]; then printf '%s\n' "${path##*/}"; fi
    done
}

merged_unit() {  # $1 = the committed unit, $2 = the installed unit: the committed one with the installed hosts line
    local line kept="" out
    if [[ -f $2 ]]; then kept="$(grep -m1 '^Environment="LLAMA_ADMIN_PANEL_HOSTS=' "$2" || true)"; fi
    while IFS= read -r line || [[ -n $line ]]; do
        if [[ -n $kept && $line == 'Environment="LLAMA_ADMIN_PANEL_HOSTS='* ]]; then line="$kept"; fi
        out+="$line"$'\n'
    done < "$1"
    printf '%s' "$out"
}

save_previous() {  # the files, the unit and the pins being replaced
    local name
    rm -rf "$BACKUP.new"
    install -d -m 0700 "$BACKUP.new" "$BACKUP.new/files"
    while IFS= read -r name; do cp -p "$PANEL/$name" "$BACKUP.new/files/"; done < <(top_files "$PANEL")
    cp -p "$UNIT" "$BACKUP.new/"
    rm -rf "$BACKUP"
    mv -T "$BACKUP.new" "$BACKUP"
}

install_files() {  # $1 = exported admin directory; every file goes to a temporary name first, then into place
    local name
    INSTALLED=()
    while IFS= read -r name; do
        install -m 0644 "$1/$name" "$PANEL/.$name.new"
        mv -f "$PANEL/.$name.new" "$PANEL/$name"
        INSTALLED+=("$name")
    done < <(top_files "$1")
}

restore_previous() {  # put the saved files, unit and pins back, restart and probe
    local name
    printf 'install-panel: putting the previous panel back\n' >&2
    for name in "${INSTALLED[@]}"; do
        if [[ ! -e $BACKUP/files/$name ]]; then rm -f "$PANEL/$name"; fi
    done
    while IFS= read -r name; do
        cp -p "$BACKUP/files/$name" "$PANEL/.$name.restore"
        mv -f "$PANEL/.$name.restore" "$PANEL/$name"
    done < <(top_files "$BACKUP/files")
    cp -p "$BACKUP/llama-swap-admin.service" "$UNIT.restore"
    mv -f "$UNIT.restore" "$UNIT"
    if [[ $REQS_CHANGED == true ]]; then
        "$PANEL/venv/bin/pip" install --disable-pip-version-check -r "$PANEL/requirements.txt" \
            || printf 'install-panel: could not reinstall the previous pins; run pip install -r %s/requirements.txt\n' \
                "$PANEL" >&2
    fi
    systemctl daemon-reload
    systemctl restart llama-swap-admin
    if probe_panel; then
        echo "install-panel: the previous panel answers again" >&2
    else
        echo "install-panel: the previous panel does not answer either: journalctl -u llama-swap-admin -n 50" >&2
    fi
}

cleanup() {
    local result=$?
    if [[ -n $SRC ]]; then rm -rf "$SRC"; fi
    if [[ $TOUCHED == true && $result -ne 0 ]]; then
        TOUCHED=false
        restore_previous || true
    fi
    exit "$result"
}

update_panel() {  # $1 = exported tree with admin/ and llama-swap-admin.service
    local name
    [[ -f $1/admin/app.py && -f $1/admin/requirements.txt && -f $1/llama-swap-admin.service ]] \
        || die "the commit has no admin/app.py, admin/requirements.txt or llama-swap-admin.service"
    [[ -x $PANEL/venv/bin/pip && -f $UNIT ]] || die "$PANEL or its unit is missing: run install.sh first"
    step "Check the new files"
    while IFS= read -r name; do
        if [[ $name == *.py ]]; then
            "$PANEL/venv/bin/python" -I -B -c 'import ast, sys; ast.parse(open(sys.argv[1]).read())' "$1/admin/$name" \
                || die "$name does not parse"
        fi
    done < <(top_files "$1/admin")
    mkdir "$1/verify"  # systemd-analyze wants a real unit name, not an arbitrary file name
    merged_unit "$1/llama-swap-admin.service" "$UNIT" > "$1/verify/llama-swap-admin.service"
    systemd-analyze verify "$1/verify/llama-swap-admin.service" || die "the unit file does not verify"
    if ! cmp -s "$1/admin/requirements.txt" "$PANEL/requirements.txt"; then REQS_CHANGED=true; fi

    step "Keep the current panel in $BACKUP"
    save_previous
    TOUCHED=true
    step "Install the new files"
    install_files "$1/admin"
    if [[ $REQS_CHANGED == true ]]; then
        step "requirements.txt changed: installing the pins into the venv"
        "$PANEL/venv/bin/pip" install --disable-pip-version-check -r "$PANEL/requirements.txt"
    fi
    install -m 0644 "$1/verify/llama-swap-admin.service" "$UNIT.new"
    mv -f "$UNIT.new" "$UNIT"
    systemctl daemon-reload
    step "Restart and probe (up to $PROBE_SECONDS s)"
    systemctl restart llama-swap-admin
    if ! probe_panel; then
        printf 'install-panel: the panel does not answer on %s\n' "$PROBE_URL" >&2
        exit 1
    fi
    TOUCHED=false
    echo "the panel answers; the previous files are in $BACKUP"
}

main() {
    [[ $EUID -eq 0 ]] || die "run it with sudo"
    [[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] || die "usage: sudo deploy/install-panel.sh <full 40-character commit sha>"
    local sha="$1"
    OWNER="$(stat -c %U "$REPO")"
    [[ $OWNER != root ]] || die "$REPO belongs to root; run the developer's checkout"
    trap cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    exec 9>"$LOCK"
    flock -n 9 || die "another install is running"

    step "Source: commit $sha, exported by $OWNER"
    as_owner git -C "$REPO" cat-file -e "$sha^{commit}" || die "$sha is not a commit in $REPO"
    as_owner git -C "$REPO" show "$sha:deploy/install-panel.sh" | cmp -s - "$SCRIPT" \
        || die "this script differs from deploy/install-panel.sh in $sha; run the committed version"
    SRC="$(mktemp -d)"
    as_owner git -C "$REPO" archive --format=tar "$sha" admin llama-swap-admin.service \
        | tar -x --no-same-owner --no-same-permissions -C "$SRC"
    if find "$SRC" ! -type f ! -type d -print -quit | grep -q .; then
        die "the exported tree contains links or special files"
    fi
    update_panel "$SRC"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
