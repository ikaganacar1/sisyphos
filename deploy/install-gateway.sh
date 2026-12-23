#!/usr/bin/env bash
# Install or upgrade sisyphos-gateway and its nginx edge (spec §13, P1b D1-D4, D9-D10, Task 8 amendments):
#   sudo deploy/install-gateway.sh <full 40-character commit sha>
#   sudo deploy/install-gateway.sh --rollback
#
# Trust model: the checkout's owner is trusted as root-equivalent (a sudoer, and root installs and runs the code they
# commit); a compromised owner account is out of scope. What this script guarantees is narrower:
# - root never runs git or Python inside the checkout, so repository configuration cannot execute as root;
# - it installs exactly the named commit, exported by the owner with `git archive`, and refuses links or special
#   files in that export;
# - it refuses to run if it differs from the committed copy of itself (an accidental local edit);
# - nothing live changes until the release venv, the PKI and the staged edge configuration have all been checked.
# The files of the release being replaced, and the gateway database as the old release left it, are kept in
# /opt/sisyphos-gateway/rollback (a newer release migrates the database and the older one refuses it, so the database
# is part of the bundle). The gateway is stopped while the database is copied. After a start the script probes the
# gateway's unix socket and exits non-zero when nothing answers; a gateway that was stopped before stays stopped.
# A running edge is restarted (not reloaded: a reload keeps the old sandbox) when its unit file changed, and checked with
# a TLS connection; if it does not come up, the previous unit file is put back and the script exits non-zero. A stopped
# edge stays stopped.
# Which bundle is kept: the bundle always belongs to the last release that is known to have worked, because it holds
# the database as that release left it (a newer release migrates the database, the older one refuses it). A release
# is known to have worked when EITHER it carries a `.good` mark in its release directory (written only after its own
# probe passed, right after its install or rollback) OR the gateway answers a probe right before it is stopped for the
# next switch (this covers releases installed by older versions of this script, which wrote no marks). The bundle is
# replaced only when the release being replaced is known to have worked; otherwise the older bundle is kept and the
# script says so (a failed release B must not overwrite the bundle of the working release A when C is installed).
# `--rollback` puts the bundle back and probes again, and refuses to run twice for the same release; it loses what the gateway stored since the upgrade, so it asks.
# Once the new release has answered, every release but it and the one the bundle goes back to is deleted.
# It never touches the firewall, containers or the 25565 listener: the cutover is a separate, explicit step.
set -euo pipefail
umask 022

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/$(basename "${BASH_SOURCE[0]}")"
REPO="$(dirname "$(dirname "$SCRIPT")")"
cd /

PREFIX=/opt/sisyphos-gateway
ETC=/etc/sisyphos
STATE=/var/lib/sisyphos-gateway
LOCK=/run/sisyphos-install.lock  # /run is root-only; /run/lock is world-writable
UNIT_DIR=/etc/systemd/system
LOGROTATE_FILE=/etc/logrotate.d/sisyphos-edge
SOCKET=/run/sisyphos-gateway/gateway.sock
EDGE_URL=https://127.0.0.1:25565/  # a client without a certificate gets HTTP 400 from a live edge
PAIR_LINK=/usr/local/sbin/sisyphos-pair
DOCTOR_LINK=/usr/local/bin/sisyphos-doctor
DOCTOR_UNITS=(sisyphos-doctor.socket sisyphos-doctor@.service sisyphos-doctor-probe.service sisyphos-doctor-probe.timer)
BACKUP_LINK=/usr/local/sbin/sisyphos-backup
BACKUP_UNITS=(sisyphos-backup.service sisyphos-backup.timer)
REPAIR_UNITS=(sisyphos-repair-engine.service sisyphos-repair-speech.service sisyphos-repair-search.service sisyphos-repair-backup.service)
REPAIR_RULE=/etc/polkit-1/rules.d/50-sisyphos-repair.rules
BACKUP_DIR=/mnt/2tb_ssd/sisyphos-backup  # on another disk than the system; the unit and the command name it too
PROBE_SECONDS=30  # how long a started gateway has to answer on its socket
PROBE_SLEEP=1
SRC=""
STOPPED=false  # this run stopped the gateway and has not started it again yet

say() { printf '%s\n' "$*" >&2 || true; }   # messages never stop a restore: a dead terminal makes printf fail
note() { printf '%s\n' "$*" || true; }
step() { printf '\n== %s\n' "$*" || true; }
die() { say "install-gateway: $*"; exit 1; }

as_owner() {  # run a command as the checkout's owner with a clean environment: never as root inside the checkout
    runuser -u "$OWNER" -- env -i PATH=/usr/bin:/bin LC_ALL=C.UTF-8 GIT_NO_REPLACE_OBJECTS=1 "$@"
}

host_value() {  # KEY from deploy/host.env, read as data by the owner, never sourced; must be an IP address
    local value
    value="$(printf '%s\n' "$HOST_ENV" | grep -E "^$1=" | tail -n 1 | cut -d= -f2- | tr -d '"[:space:]')" || true
    /usr/bin/python3 -I -c 'import ipaddress, sys; ipaddress.ip_address(sys.argv[1])' "$value" 2>/dev/null \
        || die "$1 in deploy/host.env is not an IP address"
    printf '%s' "$value"
}

cleanup() {  # on any exit: drop the export, and never leave behind a gateway that this run stopped
    local result=$?
    if [[ -n $SRC ]]; then rm -rf "$SRC"; fi
    if [[ $STOPPED == true ]]; then
        STOPPED=false
        say "install-gateway: stopped before it finished; starting the gateway again"
        systemctl restart sisyphos-gateway || true
    fi
    exit "$result"
}

set_traps() {  # HUP is a dropped terminal (ssh): it must end the run through cleanup like INT and TERM do
    trap cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP
}

unit_wanted() {  # $1 = unit: was it meant to run? A crash-looping one is "activating" or "failed", not "active"
    case "$(systemctl show -p ActiveState --value "$1" 2>/dev/null || true)" in
        active|activating|reloading|failed) return 0 ;;
    esac
    return 1
}
gateway_wanted() { unit_wanted sisyphos-gateway; }

probe_edge() {  # the unit is active and answers a client without a certificate with 400, as the edge must
    local deadline=$((SECONDS + PROBE_SECONDS)) code
    while ((SECONDS < deadline)); do
        if systemctl is-active --quiet sisyphos-edge; then
            code="$(curl -sk -o /dev/null -w '%{http_code}' --connect-timeout 2 --max-time 5 "$EDGE_URL" 2>/dev/null \
                    || true)"
            if [[ $code == 400 ]]; then return 0; fi  # nginx itself rejects a client without a certificate
        fi
        sleep "$PROBE_SLEEP"
    done
    return 1
}

refresh_edge() {  # $1 = a copy of the edge unit that was installed before ("" if none), $2 = true if the unit changed
    if [[ $2 != true ]]; then
        if systemctl is-active --quiet sisyphos-edge; then
            systemctl reload sisyphos-edge || {
                say "install-gateway: systemctl reload sisyphos-edge FAILED; the edge keeps its old configuration"
                say "  look at: journalctl -u sisyphos-edge -n 50 --no-pager"
                return 1
            }
        fi
        return 0
    fi
    # A reload keeps the old sandbox: a unit that cannot start would only show at the next reboot. A stopped edge stays so.
    unit_wanted sisyphos-edge || return 0
    systemctl restart sisyphos-edge || true
    if probe_edge; then note "the edge answers on $EDGE_URL"; return 0; fi
    say "install-gateway: THE EDGE DID NOT COME UP WITH THE NEW UNIT FILE (port 25565 would be dead)"
    say "  look at: journalctl -u sisyphos-edge -n 50 --no-pager"
    if [[ -z $1 ]]; then return 1; fi
    put "$1" "$UNIT_DIR/sisyphos-edge.service"
    systemctl daemon-reload
    systemctl restart sisyphos-edge || true
    if probe_edge; then
        say "install-gateway: the previous edge unit is back and the edge answers; the rest of the release stays installed"
    else
        say "install-gateway: THE EDGE IS DOWN, also with the previous unit file; port 25565 does not answer"
    fi
    return 1
}

gateway_answers() {  # once: the app itself must answer /hello without a certificate header with 401 and its own code
    local out code body
    out="$(curl -s -w '\n%{http_code}' --connect-timeout 2 --max-time 5 \
               --unix-socket "$SOCKET" http://localhost/api/v1/hello 2>/dev/null || true)"
    code="${out##*$'\n'}"
    body="${out%$'\n'*}"
    # A listening but broken release (500, 502, 503, an HTML error page) must not pass, nor get a .good mark.
    [[ $code == 401 && $body == *'"code":"unauthorized"'* ]]
}

probe_gateway() {  # gives up after PROBE_SECONDS
    local deadline=$((SECONDS + PROBE_SECONDS))
    while ((SECONDS < deadline)); do
        if gateway_answers; then return 0; fi
        sleep "$PROBE_SLEEP"
    done
    return 1
}

probe_or_die() {
    step "Probe the gateway (up to $PROBE_SECONDS s)"
    if ! probe_gateway; then
        say "install-gateway: the gateway does not answer on $SOCKET"
        say "  look at:   journalctl -u sisyphos-gateway -n 50 --no-pager"
        say "  roll back: sudo deploy/install-gateway.sh --rollback"
        exit 1
    fi
    note "the gateway answers"
}

bundle_files() {  # the files a release replaces, by their place; the bundle keeps them under their base names
    printf '%s\n' "$ETC/host.env" "$ETC/capabilities.yaml" "$ETC/edge/nginx.conf" \
        "$UNIT_DIR/sisyphos-gateway.service" "$UNIT_DIR/sisyphos-edge.service" "$LOGROTATE_FILE"
}

save_bundle() {  # $1 = the release link being replaced; the gateway must be stopped
    local file
    rm -rf "$PREFIX/rollback.new"
    install -d -m 0700 "$PREFIX/rollback.new"
    printf '%s\n' "$1" > "$PREFIX/rollback.new/release"
    while IFS= read -r file; do
        if [[ -e $file ]]; then cp -p "$file" "$PREFIX/rollback.new/"; fi
    done < <(bundle_files)
    if [[ -f $STATE/gateway.sqlite ]]; then
        cp -p "$STATE/gateway.sqlite" "$PREFIX/rollback.new/"
        if [[ -e $STATE/gateway.sqlite-journal ]]; then cp -p "$STATE/gateway.sqlite-journal" "$PREFIX/rollback.new/"; fi
        printf 'present\n' > "$PREFIX/rollback.new/database"
    else
        printf 'absent\n' > "$PREFIX/rollback.new/database"
    fi
    rm -rf "$PREFIX/rollback"
    mv -T "$PREFIX/rollback.new" "$PREFIX/rollback"
}

put() {  # $1 = file, $2 = place: copy keeping owner and mode, then rename into place
    cp -p "$1" "$2.restore" && mv -f "$2.restore" "$2"
}

# The device state of the database being replaced, carried into the restored snapshot. Run as the service user with the
# system Python in isolated mode: never code from the checkout. Exit 0: done and checked; 2: the current database cannot
# be read; 3: the schemas have too few columns in common; 4: the result did not check out (nothing is committed then).
read -r -d '' RECONCILE_PY <<'PY' || true
import sqlite3, sys

def fail(code, message):
    print("reconcile: " + message, file=sys.stderr)
    sys.exit(code)

current_path, restored_path = sys.argv[1], sys.argv[2]
try:
    cur = sqlite3.connect(current_path, timeout=5)
    if cur.execute("PRAGMA quick_check").fetchone()[0] != "ok":
        fail(2, "the current database fails its integrity check")
    cur_cols = [row[1] for row in cur.execute("PRAGMA table_info(devices)")]
except sqlite3.Error as error:
    fail(2, "cannot read the current database: %s" % error)
if not cur_cols:
    fail(2, "the current database has no devices table")
rest = sqlite3.connect(restored_path, timeout=5, isolation_level=None)
rest_cols = [row[1] for row in rest.execute("PRAGMA table_info(devices)")]
common = [column for column in cur_cols if column in rest_cols]
if not {"id", "name", "cert_sha256", "created_at", "revoked_at"} <= set(common):
    fail(3, "the two devices tables share too few columns: %s" % common)
select = ", ".join(common)
cur_rows = [dict(zip(common, row)) for row in cur.execute("SELECT %s FROM devices ORDER BY created_at" % select)]
known = {row[0]: row[1] for row in rest.execute("SELECT cert_sha256, revoked_at FROM devices")}
ids = {row[0] for row in rest.execute("SELECT id FROM devices")}
revoked, added, skipped = 0, 0, []
rest.execute("BEGIN IMMEDIATE")
try:
    for row in cur_rows:  # first the revocations: a name freed here may be taken by a device added below
        fingerprint = row["cert_sha256"]
        if fingerprint in known and row["revoked_at"] and not known[fingerprint]:
            rest.execute("UPDATE devices SET revoked_at = ? WHERE cert_sha256 = ?", (row["revoked_at"], fingerprint))
            revoked += 1
    for row in cur_rows:  # then the phones paired (and maybe revoked) since the snapshot
        if row["cert_sha256"] in known:
            continue
        if row["id"] in ids:
            skipped.append(row["name"])
            continue
        rest.execute("SAVEPOINT one")
        try:
            rest.execute("INSERT INTO devices (%s) VALUES (%s)" % (select, ", ".join("?" * len(common))),
                         [row[column] for column in common])
            rest.execute("RELEASE one")
            added += 1
        except sqlite3.IntegrityError:
            rest.execute("ROLLBACK TO one")
            rest.execute("RELEASE one")
            skipped.append(row["name"])
    for row in cur_rows:  # check before anything is committed: every revocation holds
        if row["revoked_at"]:
            found = rest.execute("SELECT revoked_at FROM devices WHERE cert_sha256 = ?", (row["cert_sha256"],)).fetchone()
            if found is not None and not found[0]:
                raise RuntimeError("revocation of %s did not hold" % row["name"])
    rest.execute("COMMIT")
except Exception as error:
    rest.execute("ROLLBACK")
    fail(4, "not applied: %s" % error)
if rest.execute("PRAGMA quick_check").fetchone()[0] != "ok":
    fail(4, "the restored database fails its integrity check")
print("devices carried over: %d revocations, %d phones paired since the snapshot" % (revoked, added))
if skipped:
    print("not carried over (a clash with the snapshot; they must pair again): %s" % ", ".join(skipped))
PY

read -r -d '' LIST_PY <<'PY' || true
import sqlite3, sys
connection = sqlite3.connect(sys.argv[1], timeout=5)
for name, fingerprint, created in connection.execute(
        "SELECT name, cert_sha256, created_at FROM devices WHERE revoked_at IS NULL ORDER BY created_at"):
    print("  %s  (certificate %s, paired %s)" % (name, fingerprint[:12], created))
PY

as_service() { runuser -u sisyphos -- "$@"; }  # the service user owns the database files; root does not run this code
reconcile_devices() { as_service /usr/bin/python3 -I -c "$RECONCILE_PY" "$1" "$2"; }
list_devices_of() { as_service /usr/bin/python3 -I -c "$LIST_PY" "$1"; }

doctor_off() {  # the current release has no doctor: nothing of a newer one may stay reachable
    local name
    [[ -e $UNIT_DIR/sisyphos-doctor.socket ]] || return 0
    systemctl disable --now sisyphos-doctor.socket sisyphos-doctor-probe.timer || true
    for name in "${DOCTOR_UNITS[@]}"; do rm -f "$UNIT_DIR/$name"; done
    rm -f "$DOCTOR_LINK"
    systemctl daemon-reload
    note "This release has no doctor; the installed one is switched off."
}

doctor_unknown() {  # $1 = the owner: what the doctor could not read, one per line; fails when it does not answer
    runuser -u "$1" -- "$PREFIX/current/bin/sisyphos-doctor" --json | /usr/bin/python3 -I -c '
import json, sys
for item in json.load(sys.stdin)["unknown"]:
    print("  %s: %s" % (item["check"], item["reason"]))'
}

# The doctor follows the current release, after an install and after a rollback, from the unit files in that release.
# It never decides over the gateway: a doctor that does not work is reported and everything else stays.
doctor_follows() {
    local units="$PREFIX/current/doctor-units" name owner unknown
    if [[ ! -d $units ]]; then doctor_off; return 0; fi
    step "Doctor (read-only diagnosis)"
    for name in "${DOCTOR_UNITS[@]}"; do install -m 0644 "$units/$name" "$UNIT_DIR/$name" || return 1; done
    ln -sfn "$PREFIX/current/bin/sisyphos-doctor" "$DOCTOR_LINK" || return 1
    systemctl daemon-reload || return 1
    systemctl enable --now sisyphos-doctor-probe.timer || return 1
    systemctl start sisyphos-doctor-probe.service || say "install-gateway: the container list could not be written"
    systemctl enable sisyphos-doctor.socket || return 1
    systemctl restart sisyphos-doctor.socket || return 1
    owner="$(sed -n 's/^SocketUser=//p' "$units/sisyphos-doctor.socket")"
    if ! unknown="$(doctor_unknown "$owner")"; then
        say "install-gateway: the doctor does not answer; look at: journalctl -u 'sisyphos-doctor@*' -n 50 --no-pager"
        return 1
    fi
    note "the doctor answers; try: sisyphos-doctor"
    if [[ -n $unknown ]]; then say "install-gateway: the doctor could not read:"; say "$unknown"; fi
}

# The repairs the phone may approve: units with a fixed command, and the rule that lets the gateway start exactly these.
# They follow the current release. The rule goes first when they go and comes last when they come.
repairs_follow() {
    local units="$PREFIX/current/repair-units" name
    if [[ ! -d $units ]]; then
        [[ -e $REPAIR_RULE ]] || return 0
        rm -f "$REPAIR_RULE" || return 1
        for name in "${REPAIR_UNITS[@]}"; do rm -f "$UNIT_DIR/$name"; done
        systemctl daemon-reload
        note "This release has no approved repairs; the installed ones are removed."
        return 0
    fi
    for name in "${REPAIR_UNITS[@]}"; do install -m 0644 "$units/$name" "$UNIT_DIR/$name" || return 1; done
    systemctl daemon-reload || return 1
    install -m 0644 "$units/${REPAIR_RULE##*/}" "$REPAIR_RULE" || return 1
}

backup_off() {  # the current release has no backup command; what was backed up stays
    local name
    [[ -e $UNIT_DIR/sisyphos-backup.timer ]] || return 0
    systemctl disable --now sisyphos-backup.timer || true
    for name in "${BACKUP_UNITS[@]}"; do rm -f "$UNIT_DIR/$name"; done
    rm -f "$BACKUP_LINK"
    systemctl daemon-reload
    note "This release has no nightly backup; the installed one is switched off. The backups in $BACKUP_DIR stay."
}

# Follows the current release like the doctor does, and like it never decides over the gateway. The first backup is
# taken right away, so that a disk or a permission that is wrong shows now and not tomorrow.
backup_follows() {
    local units="$PREFIX/current/backup-units" name
    if [[ ! -d $units ]]; then backup_off; return 0; fi
    step "Nightly backup"
    if [[ -d $(dirname "$BACKUP_DIR") && ! -e $BACKUP_DIR ]]; then install -d -m 0700 -o root -g root "$BACKUP_DIR" || return 1; fi
    for name in "${BACKUP_UNITS[@]}"; do install -m 0644 "$units/$name" "$UNIT_DIR/$name" || return 1; done
    ln -sfn "$PREFIX/current/bin/sisyphos-backup" "$BACKUP_LINK" || return 1
    systemctl daemon-reload || return 1
    systemctl enable --now sisyphos-backup.timer || return 1
    if ! "$BACKUP_LINK" now; then
        say "install-gateway: no backup could be taken; look at: journalctl -u sisyphos-backup -n 50 --no-pager"
        return 1
    fi
}

release_is_good() {  # $1 = release link (releases/<sha>): see the header for how the two rules combine
    if [[ -f $PREFIX/$1/.good ]]; then return 0; fi
    if [[ $2 == true ]] && gateway_answers; then touch "$PREFIX/$1/.good"; return 0; fi
    return 1
}

remove_old_releases() {  # what is neither current nor where --rollback goes back to; each is about 140 MB
    local entry back=""
    if [[ -f $PREFIX/rollback/release ]]; then back="$(<"$PREFIX/rollback/release")"; fi
    for entry in "$PREFIX"/releases/*; do
        entry="releases/${entry##*/}"
        [[ $entry =~ ^releases/[0-9a-f]{40}$ && $entry != "$back" && $entry != "$(readlink "$PREFIX/current")" ]] || continue
        rm -rf "${PREFIX:?}/$entry" || say "install-gateway: $PREFIX/$entry could not be removed"
    done
}

switch_release() {  # $1 = sha; the release, PKI and staged configuration are ready
    local sha="$1" name previous running=false switching=false edge_changed=false edge_prev="" edge_ok=true
    local keep="" older="" doctor_ok=true backup_ok=true repairs_ok=true
    previous="$(readlink "$PREFIX/current" 2>/dev/null || true)"
    if [[ -n $previous && $previous != "releases/$sha" ]]; then switching=true; fi
    if gateway_wanted; then running=true; fi
    if [[ $switching == true ]]; then
        if [[ -f $PREFIX/rollback/release ]]; then older="$(<"$PREFIX/rollback/release")"; fi
        if [[ -n $older ]] && ! release_is_good "$previous" "$running"; then
            keep="$older"
            say "install-gateway: $previous is not known to have worked (no mark, and the gateway does not answer now);"
            say "  keeping the older rollback bundle ($older) instead of replacing it with one taken from $previous"
        else
            # Keep what the replaced release ran with; a re-install of the same release keeps the older bundle.
            if [[ $running == true ]]; then STOPPED=true; systemctl stop sisyphos-gateway; fi
            save_bundle "$previous"
        fi
    fi
    for name in host.env capabilities.yaml edge/nginx.conf; do
        mv -f "$ETC/$name.new" "$ETC/$name"
    done
    ln -sfn "releases/$sha" "$PREFIX/current.new"
    mv -T "$PREFIX/current.new" "$PREFIX/current"
    ln -sfn "$PREFIX/current/bin/sisyphos-pair" "$PAIR_LINK"
    if ! cmp -s "$SRC/deploy/systemd/sisyphos-edge.service" "$UNIT_DIR/sisyphos-edge.service"; then
        edge_changed=true
        if [[ -f $UNIT_DIR/sisyphos-edge.service ]]; then
            edge_prev="$PREFIX/sisyphos-edge.service.before"
            cp -p "$UNIT_DIR/sisyphos-edge.service" "$edge_prev"
        fi
    fi
    install -m 0644 "$SRC/deploy/systemd/sisyphos-gateway.service" "$SRC/deploy/systemd/sisyphos-edge.service" \
        "$UNIT_DIR/"
    install -m 0644 "$SRC/deploy/logrotate/sisyphos-edge" "$LOGROTATE_FILE"
    systemctl daemon-reload
    if [[ $running == true ]]; then systemctl restart sisyphos-gateway; STOPPED=false; fi
    refresh_edge "$edge_prev" "$edge_changed" || edge_ok=false
    repairs_follow || repairs_ok=false
    backup_follows || backup_ok=false  # before the doctor: it reads the backup's record
    doctor_follows || doctor_ok=false  # before the probe: a dead gateway is when the doctor is needed
    note ""
    note "Installed release $sha (previous: ${previous:-none})."
    if [[ $running == true ]]; then
        probe_or_die
        touch "$PREFIX/releases/$sha/.good"  # only now: its probe passed
        remove_old_releases
    else
        note "The gateway was not running and stays stopped."
    fi
    if [[ $switching == true ]]; then
        note "Rollback: sudo deploy/install-gateway.sh --rollback (puts the files and the database from $PREFIX/rollback"
        note "back; messages written after this upgrade are lost)."
        if [[ -n $keep ]]; then note "That bundle returns to $keep, the last release known to have worked."; fi
    fi
    [[ $edge_ok == true ]] || die "the release is installed, but the edge needs attention (see above)"
    [[ $doctor_ok == true ]] || die "the release is installed and the gateway is not affected, but the doctor needs attention (see above)"
    [[ $backup_ok == true ]] || die "the release is installed and the gateway is not affected, but the nightly backup needs attention (see above)"
    [[ $repairs_ok == true ]] || die "the release is installed and the gateway is not affected, but the approved repairs could not be set up (see above)"
}

rollback_release() {
    local release file name running=false answer saved staged reconcile_status edge_changed=false edge_prev="" edge_ok=true
    local doctor_ok=true backup_ok=true repairs_ok=true
    [[ -f $PREFIX/rollback/release ]] || die "there is no rollback bundle in $PREFIX/rollback; nothing to roll back to"
    release="$(<"$PREFIX/rollback/release")"
    [[ $release =~ ^releases/[0-9a-f]{40}$ && -f $PREFIX/$release/.complete ]] \
        || die "the bundle names $release, which is not an installed release"
    [[ -f $PREFIX/rollback/database ]] \
        || die "the bundle has no database record (made by an older installer); restore by hand"
    [[ $(readlink "$PREFIX/current" 2>/dev/null || true) != "$release" ]] \
        || die "$release is already the current release (it was rolled back already); nothing to do"
    note "Rolling back to $release. The gateway database goes back to the copy taken at the last upgrade:"
    note "messages and conversations written since then are lost (the current database is kept in"
    printf '%s/rolled-back/<time>). Type "yes" to continue: ' "$PREFIX" || true
    read -r answer || answer=""
    [[ $answer == yes ]] || die "not confirmed; nothing changed"
    # From here on nothing may interrupt the restore halfway: INT and TERM are ignored, and a dropped terminal only
    # silences the output (a half-moved database would be worse than a finished rollback nobody watched).
    trap '' INT TERM
    trap 'exec >/dev/null 2>&1' HUP
    if gateway_wanted; then running=true; fi
    if [[ $running == true ]]; then STOPPED=true; systemctl stop sisyphos-gateway; fi
    if [[ $(<"$PREFIX/rollback/database") == present ]]; then
        # The snapshot predates the upgrade: a phone revoked since then would be authorized again. So the restored
        # database is prepared beside the live one, takes over its device state there, and only then replaces it. If
        # that fails and the owner does not accept the old device list, nothing has changed: no half-restored
        # database is left for the next boot to start with.
        staged="$STATE/.rollback-restored.sqlite"
        rm -f "$staged" "$staged-journal"
        cp -p "$PREFIX/rollback/gateway.sqlite" "$staged"
        if [[ -e $PREFIX/rollback/gateway.sqlite-journal ]]; then
            cp -p "$PREFIX/rollback/gateway.sqlite-journal" "$staged-journal"
        fi
        reconcile_status=0
        if [[ -e $STATE/gateway.sqlite ]]; then
            reconcile_devices "$STATE/gateway.sqlite" "$staged" || reconcile_status=$?
        else
            say "install-gateway: there is no current database in $STATE."
            reconcile_status=missing
        fi
        if [[ $reconcile_status != 0 ]]; then
            say "install-gateway: THE DEVICE STATE OF THE CURRENT DATABASE COULD NOT BE CARRIED OVER ($reconcile_status)."
            say "  Phones revoked since the upgrade may be authorized again. The restored database authorizes:"
            list_devices_of "$staged" >&2 || say "  (it cannot be read either)"
            printf 'Type "authorize" to go on with exactly these phones, anything else changes nothing: ' || true
            read -r answer || answer=""
            if [[ $answer != authorize ]]; then
                rm -f "$staged" "$staged-journal"
                die "not authorized; nothing changed (the current release and its database stay)"
            fi
        fi
        # Outside the bundle, so that the next upgrade (which replaces the bundle) cannot delete it; never reused.
        saved="$PREFIX/rolled-back/$(date -u +%Y%m%dT%H%M%SZ)"
        install -d -m 0700 "$PREFIX/rolled-back"
        mkdir -m 0700 "$saved" || die "$saved exists already; not overwriting it"
        for name in gateway.sqlite gateway.sqlite-journal; do
            if [[ -e $STATE/$name ]]; then cp -p "$STATE/$name" "$saved/$name"; fi
        done
        rm -f "$STATE/gateway.sqlite-journal"  # it belongs to the database that is replaced now
        if [[ -e $staged-journal ]]; then mv -f "$staged-journal" "$STATE/gateway.sqlite-journal"; fi
        mv -f "$staged" "$STATE/gateway.sqlite"
    else
        note "The bundle has no database (there was none): the current one is left as it is."
    fi
    if [[ -f $PREFIX/rollback/sisyphos-edge.service ]] \
            && ! cmp -s "$PREFIX/rollback/sisyphos-edge.service" "$UNIT_DIR/sisyphos-edge.service"; then
        edge_changed=true
        edge_prev="$PREFIX/sisyphos-edge.service.before"
        cp -p "$UNIT_DIR/sisyphos-edge.service" "$edge_prev"
    fi
    while IFS= read -r file; do
        if [[ -e $PREFIX/rollback/${file##*/} ]]; then put "$PREFIX/rollback/${file##*/}" "$file"; fi
    done < <(bundle_files)
    ln -sfn "$release" "$PREFIX/current.new"
    mv -T "$PREFIX/current.new" "$PREFIX/current"
    systemctl daemon-reload
    if [[ $running == true ]]; then systemctl restart sisyphos-gateway; STOPPED=false; fi
    refresh_edge "$edge_prev" "$edge_changed" || edge_ok=false
    repairs_follow || repairs_ok=false
    backup_follows || backup_ok=false  # before the doctor: it reads the backup's record
    doctor_follows || doctor_ok=false  # before the probe: a dead gateway is when the doctor is needed
    note ""
    note "Rolled back to $release."
    if [[ $running == true ]]; then
        probe_or_die
        touch "$PREFIX/$release/.good"
    else
        note "The gateway was not running and stays stopped."
    fi
    [[ $edge_ok == true ]] || die "rolled back, but the edge needs attention (see above)"
    [[ $doctor_ok == true ]] || die "rolled back, but the doctor needs attention (see above)"
    [[ $backup_ok == true ]] || die "rolled back, but the nightly backup needs attention (see above)"
    [[ $repairs_ok == true ]] || die "rolled back, but the approved repairs could not be set up (see above)"
}

main() {
    [[ $EUID -eq 0 ]] || die "run it with sudo"
    set_traps
    if [[ $# -eq 1 && $1 == --rollback ]]; then
        exec 9>"$LOCK"
        flock -n 9 || die "another install is running"
        rollback_release
        return 0
    fi
    [[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] \
        || die "usage: sudo deploy/install-gateway.sh <full 40-character commit sha> | --rollback"
    local sha="$1"
    OWNER="$(stat -c %U "$REPO")"
    [[ $OWNER != root ]] || die "$REPO belongs to root; run the developer's checkout"
    [[ $OWNER =~ ^[a-z_][a-z0-9_-]*$ ]] || die "unexpected user name: $OWNER"  # it goes into a unit file
    exec 9>"$LOCK"
    flock -n 9 || die "another install is running"

    step "Source: commit $sha, exported by $OWNER"
    as_owner git -C "$REPO" cat-file -e "$sha^{commit}" || die "$sha is not a commit in $REPO"
    as_owner git -C "$REPO" show "$sha:deploy/install-gateway.sh" | cmp -s - "$SCRIPT" \
        || die "this script differs from deploy/install-gateway.sh in $sha; run the committed version"
    HOST_ENV="$(as_owner cat "$REPO/deploy/host.env")" || die "create deploy/host.env from deploy/host.env.example"
    local public_ip lan_ip
    public_ip="$(host_value PUBLIC_IP)"
    lan_ip="$(host_value LAN_IP)"
    SRC="$(mktemp -d)"
    as_owner git -C "$REPO" archive --format=tar "$sha" gateway deploy \
        | tar -x --no-same-owner --no-same-permissions -C "$SRC"
    if find "$SRC" ! -type f ! -type d -print -quit | grep -q .; then
        die "the exported tree contains links or special files"
    fi

    step "System user"
    if ! id sisyphos >/dev/null 2>&1; then
        useradd --system --user-group --home-dir "$STATE" --no-create-home --shell /usr/sbin/nologin sisyphos
    fi
    if ! id sisyphos-doctor >/dev/null 2>&1; then  # reads the journal and nothing else that is private
        local group=(--user-group)
        if getent group sisyphos-doctor >/dev/null; then group=(--gid sisyphos-doctor); fi  # the panel's installer made it
        useradd --system "${group[@]}" --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin sisyphos-doctor
    fi
    install -d -m 0755 "$ETC" "$ETC/edge" "$PREFIX" "$PREFIX/releases" /run/sisyphos-edge /var/log/sisyphos-edge
    install -d -m 0700 -o sisyphos -g sisyphos "$STATE"

    step "Release $sha (hash-pinned wheels)"
    local target="$PREFIX/releases/$sha"
    if [[ ! -f $target/.complete ]]; then
        rm -rf "$target"
        /usr/bin/python3 -I -m venv "$target"
        "$target/bin/python" -I -m pip install --quiet --no-input --require-virtualenv --only-binary=:all: \
            --require-hashes -r "$SRC/gateway/requirements.lock"
        "$target/bin/python" -I -m pip install --quiet --no-input --require-virtualenv --no-deps --no-index \
            --no-build-isolation "$SRC/gateway"
        "$target/bin/python" -I -m pip check
        "$target/bin/python" -I -c "import sisyphos_gateway.api, sisyphos_gateway.pair, sisyphos_gateway.edge"
        # The extractor child must start from this release: a plain text of 250+ characters comes back as JSON.
        local sample
        sample="$(printf 'Sisyphos smoke test sentence. %.0s' {1..10})"
        printf '%s' "$sample" | "$target/bin/python" -I -m sisyphos_gateway.extract text http://example.invalid/ \
            | "$target/bin/python" -I -c 'import json, sys; assert "text" in json.loads(sys.stdin.read())' \
            || die "extractor smoke test failed"
        "$target/bin/python" -I -c "import sisyphos_gateway.doctor.serve, sisyphos_gateway.doctor.cli, sisyphos_gateway.doctor.probe"
        install -d -m 0755 "$target/doctor-units"
        local name
        for name in "${DOCTOR_UNITS[@]}"; do
            sed "s/@OWNER@/$OWNER/" "$SRC/deploy/systemd/$name" > "$target/doctor-units/$name"
        done
        local home
        home="$(getent passwd "$OWNER" | cut -d: -f6)"
        [[ $home =~ ^/[A-Za-z0-9._/-]+$ ]] || die "the home folder of $OWNER has a name a unit file cannot hold"
        "$target/bin/python" -I -c "import sisyphos_gateway.backup"
        install -d -m 0755 "$target/backup-units"
        for name in "${BACKUP_UNITS[@]}"; do
            sed "s|@OWNER_HOME@|$home|" "$SRC/deploy/systemd/$name" > "$target/backup-units/$name"
        done
        install -d -m 0755 "$target/repair-units"
        for name in "${REPAIR_UNITS[@]}"; do install -m 0644 "$SRC/deploy/systemd/$name" "$target/repair-units/"; done
        install -m 0644 "$SRC/deploy/polkit/${REPAIR_RULE##*/}" "$target/repair-units/"
        touch "$target/.complete"
    fi

    step "PKI (created once; a broken PKI stops here)"
    "$target/bin/python" -I -m sisyphos_gateway.pair init --public-ip "$public_ip" --lan-ip "$lan_ip"

    step "Edge configuration (staged and tested before it replaces anything)"
    "$target/bin/python" -I -m sisyphos_gateway.edge --template "$SRC/deploy/edge/nginx.conf.template" \
        --out "$ETC/edge/nginx.conf.new" \
        --set "USER_LINE=user www-data sisyphos;" \
        --set RUN_DIR=/run/sisyphos-edge \
        --set LOG_DIR=/var/log/sisyphos-edge \
        --set LISTEN=25565 \
        --set GATEWAY_SOCKET=/run/sisyphos-gateway/gateway.sock \
        --set "SERVER_CHAIN=$ETC/pki/server-chain.crt" \
        --set "SERVER_KEY=$ETC/pki/server.key" \
        --set "DEVICE_CA=$ETC/pki/device-ca.crt"
    nginx -t -q -e /var/log/sisyphos-edge/error.log -c "$ETC/edge/nginx.conf.new"
    (umask 077; printf 'PUBLIC_IP=%s\nLAN_IP=%s\n' "$public_ip" "$lan_ip" > "$ETC/host.env.new")
    install -m 0644 "$SRC/gateway/capabilities.yaml" "$ETC/capabilities.yaml.new"

    step "Switch to release $sha"
    switch_release "$sha"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
