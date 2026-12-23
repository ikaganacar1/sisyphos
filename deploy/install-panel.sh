#!/usr/bin/env bash
# Install the admin panel in /opt/llama-swap-admin, or update it to a commit; deploy/install-router.sh comes first:
#   sudo deploy/install-panel.sh <full 40-character commit sha>
#
# Same trust model as install-gateway.sh: root never runs git or Python inside the checkout, installs exactly the
# named commit exported by the checkout's owner with `git archive`, refuses links or special files in the export and
# refuses to run if it differs from the committed copy of itself. The python files are only parsed, never run, before
# the panel restarts.
# - The files and the unit file being replaced are kept in /var/backups/llama-swap/panel-previous.
# - The venv is left alone unless admin/requirements.txt changed; then pip installs the new pins into it.
# - The panel is restarted and probed on http://127.0.0.1:11435/api/backend-options, which it answers by itself. The old
#   panel is asked first: if it answered 2xx, the new one must too; if it did not, any HTTP answer counts. If anything
#   fails after the files were replaced, or the probe is not satisfied, the old files, unit and pins are put back and
#   probed the same way.
# - It never touches /etc/llama-swap, the panel's state (the observations database, downloads), llama-swap or its
#   service. Every `Environment="LLAMA_ADMIN_...` line of the installed unit is kept as installed (also one the committed
#   unit lacks): the repository only holds placeholders, and the owner's settings live in the installed unit.
set -euo pipefail
umask 022

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/$(basename "${BASH_SOURCE[0]}")"
REPO="$(dirname "$(dirname "$SCRIPT")")"
cd /

PANEL=/opt/llama-swap-admin
UNIT=/etc/systemd/system/llama-swap-admin.service
BACKUP=/var/backups/llama-swap/panel-previous
ROUTER_ETC=/etc/llama-swap
RULE=/etc/polkit-1/rules.d/49-llama-swap-admin.rules  # lets the panel restart llama-swap, and nothing else
DOWNLOADS=/mnt/2tb_ssd/gguf_models/huggingface
LOCK=/run/sisyphos-panel-install.lock
# A path the panel answers by itself (a static file): /api/status needs llama-swap, and a good update must not be rolled
# back because the router happens to be down.
PROBE_URL=http://127.0.0.1:11435/api/backend-options
PROBE_SECONDS=30
PROBE_SLEEP=1
SRC=""
TOUCHED=false  # the panel's files were replaced and the update has not succeeded yet
REQS_CHANGED=false
INSTALLED=()   # base names written into $PANEL by this run

say() { printf '%s\n' "$*" >&2 || true; }   # messages never stop a restore: a dead terminal makes printf fail
note() { printf '%s\n' "$*" || true; }
step() { printf '\n== %s\n' "$*" || true; }
die() { say "install-panel: $*"; exit 1; }

as_owner() {  # run a command as the checkout's owner with a clean environment: never as root inside the checkout
    runuser -u "$OWNER" -- env -i PATH=/usr/bin:/bin LC_ALL=C.UTF-8 GIT_NO_REPLACE_OBJECTS=1 "$@"
}

OLD_CODE=""  # what the panel answered on PROBE_URL before the update: "" if it did not answer

panel_code() {  # the HTTP status of PROBE_URL, "" if nothing answered
    local code
    code="$(curl -s -o /dev/null -w '%{http_code}' --connect-timeout 2 --max-time 5 "$PROBE_URL" 2>/dev/null || true)"
    if [[ $code != 000 ]]; then printf '%s' "$code"; fi
}

probe_panel() {  # satisfied by a 2xx if the old panel answered 2xx, else by any HTTP answer; gives up after PROBE_SECONDS
    local deadline=$((SECONDS + PROBE_SECONDS)) code
    while ((SECONDS < deadline)); do
        code="$(panel_code)"
        if [[ -n $code ]]; then
            if [[ $OLD_CODE != 2?? || $code == 2?? ]]; then return 0; fi
        fi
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

merged_unit() {  # $1 = the committed unit, $2 = the installed unit: the committed one with the installed LLAMA_ADMIN_ lines
    local line kept name out="" installed=() used=" "
    if [[ -f $2 ]]; then
        while IFS= read -r line; do installed+=("$line"); done < <(grep '^Environment="LLAMA_ADMIN_' "$2" || true)
    fi
    while IFS= read -r line || [[ -n $line ]]; do
        if [[ $line == 'Environment="LLAMA_ADMIN_'* ]]; then
            name="${line#Environment=\"}"; name="${name%%=*}"
            for kept in "${installed[@]}"; do
                if [[ ${kept#Environment=\"} == "$name="* ]]; then line="$kept"; used+="$name "; fi
            done
        elif [[ $line == '[Install]' ]]; then  # what the committed unit lacks goes at the end of [Service]
            out+="$(extra_lines "$used" "${installed[@]}")"
        fi
        out+="$line"$'\n'
    done < "$1"
    if [[ $out != *'[Install]'* ]]; then out+="$(extra_lines "$used" "${installed[@]}")"; fi
    printf '%s' "$out"
}

extra_lines() {  # $1 = " NAME NAME " already placed; the other arguments are installed lines; one line each, with newline
    local used="$1" kept name
    shift
    for kept in "$@"; do
        name="${kept#Environment=\"}"; name="${name%%=*}"
        if [[ $used != *" $name "* ]]; then printf '%s\n' "$kept"; fi
    done
}

ensure_doctor_group() {  # the unit names it; systemd starts nothing whose group is missing. The gateway's installer adds the user
    getent group sisyphos-doctor >/dev/null || groupadd --system sisyphos-doctor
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
    say "install-panel: putting the previous panel back"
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
            || say "install-panel: could not reinstall the previous pins; run pip install -r $PANEL/requirements.txt"
    fi
    systemctl daemon-reload
    systemctl restart llama-swap-admin
    if probe_panel; then
        say "install-panel: the previous panel answers again"
    else
        say "install-panel: the previous panel does not answer either: journalctl -u llama-swap-admin -n 50"
    fi
}

cleanup() {  # the update did not finish if TOUCHED is still set, whatever the exit status says (a hangup gives 0)
    local result=$?
    if [[ -n $SRC ]]; then rm -rf "$SRC"; fi
    if [[ $TOUCHED == true ]]; then
        TOUCHED=false
        if [[ $result -eq 0 ]]; then result=1; fi
        restore_previous || true
    fi
    exit "$result"
}

set_traps() {  # HUP is a dropped terminal (ssh): it must end the run through cleanup like INT and TERM do
    trap cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP
}

first_install() {  # $1 = exported tree: makes what an update expects to find
    [[ -d $ROUTER_ETC ]] || die "there is no router here yet: run deploy/install-router.sh first"
    step "First installation of the panel"
    install -d -m 0755 "$PANEL"
    install -d -m 0755 -o llama-swap-admin -g llama-swap-admin "$DOWNLOADS"
    install -m 0644 "$1/49-llama-swap-admin.rules" "$RULE"
    /usr/bin/python3 -I -m venv "$PANEL/venv"
    "$PANEL/venv/bin/pip" install --quiet --disable-pip-version-check -r "$1/admin/requirements.txt"  # the unit's check looks for uvicorn
    install -m 0644 "$1/admin/requirements.txt" "$PANEL/"
    install -m 0644 "$1/llama-swap-admin.service" "$UNIT"  # last: without it the next run starts here again
    systemctl enable llama-swap-admin
    note "TAILSCALE_IP and TAILNET_NAME in $UNIT are placeholders: write this machine's own, or restore them with"
    note "  sudo sisyphos-backup restore <backup> panel"
}

update_panel() {  # $1 = exported tree with admin/ and llama-swap-admin.service
    local name
    [[ -f $1/admin/app.py && -f $1/admin/requirements.txt && -f $1/llama-swap-admin.service ]] \
        || die "the commit has no admin/app.py, admin/requirements.txt or llama-swap-admin.service"
    if [[ ! -x $PANEL/venv/bin/pip || ! -f $UNIT ]]; then first_install "$1"; fi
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

    OLD_CODE="$(panel_code)"  # the new panel is judged against this
    step "Keep the current panel in $BACKUP"
    save_previous
    ensure_doctor_group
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
        say "install-panel: the panel does not answer on $PROBE_URL as the old panel did (it answered ${OLD_CODE:-nothing})"
        exit 1
    fi
    TOUCHED=false
    note "the panel answers; the previous files are in $BACKUP"
}

main() {
    [[ $EUID -eq 0 ]] || die "run it with sudo"
    [[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] || die "usage: sudo deploy/install-panel.sh <full 40-character commit sha>"
    local sha="$1"
    OWNER="$(stat -c %U "$REPO")"
    [[ $OWNER != root ]] || die "$REPO belongs to root; run the developer's checkout"
    set_traps
    exec 9>"$LOCK"
    flock -n 9 || die "another install is running"

    step "Source: commit $sha, exported by $OWNER"
    as_owner git -C "$REPO" cat-file -e "$sha^{commit}" || die "$sha is not a commit in $REPO"
    as_owner git -C "$REPO" show "$sha:deploy/install-panel.sh" | cmp -s - "$SCRIPT" \
        || die "this script differs from deploy/install-panel.sh in $sha; run the committed version"
    SRC="$(mktemp -d)"
    as_owner git -C "$REPO" archive --format=tar "$sha" admin llama-swap-admin.service 49-llama-swap-admin.rules \
        | tar -x --no-same-owner --no-same-permissions -C "$SRC"
    if find "$SRC" ! -type f ! -type d -print -quit | grep -q .; then
        die "the exported tree contains links or special files"
    fi
    update_panel "$SRC"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
