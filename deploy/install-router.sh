#!/usr/bin/env bash
# Install or upgrade the router (llama-swap) from a commit, also on a machine that has nothing yet:
#   sudo deploy/install-router.sh <full 40-character commit sha>
# The panel comes after it (deploy/install-panel.sh), then the gateway. The release of llama-swap is pinned below by its
# hash. An existing /etc/llama-swap/config.yaml is never touched: a new machine starts without models, and
# `sisyphos-backup restore <backup> router` brings the owner's own configuration back. A router that is running is only
# restarted when its binary or its unit changes, and only after the owner says yes: a restart drops the loaded model and
# cuts running answers. A new router that does not answer gives way to the one before. With it comes the sweep, a timer
# that ends what a crashed model leaves on the graphics cards; that one never restarts the router. Trust model:
# install-gateway.sh.
set -euo pipefail
umask 022

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/$(basename "${BASH_SOURCE[0]}")"
REPO="$(dirname "$(dirname "$SCRIPT")")"
cd /

VERSION=277
ARCHIVE_SHA256=4491652acd9d43c6858a3bdc41a6dfd45b991aef75f654f227da689ff1c08d40
BIN=/usr/local/bin/llama-swap
ETC=/etc/llama-swap
DATA=/var/lib/llama-swap
UNIT=/etc/systemd/system/llama-swap.service
SWEEP=/usr/local/bin/llama-swap-sweep
LOCK=/run/sisyphos-router-install.lock
HEALTH_URL=http://127.0.0.1:11345/health
PROBE_SECONDS=30
SRC=""

say() { printf '%s\n' "$*" >&2 || true; }
note() { printf '%s\n' "$*" || true; }
step() { printf '\n== %s\n' "$*" || true; }
die() { say "install-router: $*"; exit 1; }
as_owner() { runuser -u "$OWNER" -- env -i PATH=/usr/bin:/bin LC_ALL=C.UTF-8 GIT_NO_REPLACE_OBJECTS=1 "$@"; }

fetch_binary() {  # $1 = where it goes; from the release archive with the pinned hash
    curl -fsSL --proto =https --proto-redir =https --retry 5 -o "$1.tar.gz" \
        "https://github.com/mostlygeek/llama-swap/releases/download/v$VERSION/llama-swap_${VERSION}_linux_amd64.tar.gz" \
        || die "could not download llama-swap v$VERSION"
    sha256sum --status -c <<<"$ARCHIVE_SHA256  $1.tar.gz" || die "the download is not the pinned release"
    tar -xzOf "$1.tar.gz" llama-swap > "$1" || die "the release archive holds no llama-swap"
    chmod 0755 "$1"
}

first_config() {  # no models: they come with the owner's backup, or from the panel
    cat <<YAML
healthCheckTimeout: 300
globalTTL: 300
unloadTimeout: 40
captureBuffer: 0
store:
  path: $DATA/activity.sqlite
# Without this llama-swap answers every browser origin with "*". It sends no CORS headers to others, but still runs their
# simple requests: it does not replace a private network.
security:
  cors:
    allowedOrigins: ["http://127.0.0.1:11345", "http://localhost:11345"]
models: {}
YAML
}

answers() {
    local deadline=$((SECONDS + PROBE_SECONDS))
    while ((SECONDS < deadline)); do
        if curl -fsS -o /dev/null --connect-timeout 2 --max-time 5 "$HEALTH_URL" 2>/dev/null; then return 0; fi
        sleep 1
    done
    return 1
}

prepare() {  # $1 = the account the router runs as, from its unit
    # The panel edits the configuration, so the folder belongs to its group.
    getent passwd llama-swap-admin >/dev/null \
        || useradd --system --user-group --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin llama-swap-admin
    install -d -m 2770 -o root -g llama-swap-admin "$ETC" "$ETC/backups"
    install -d -m 0750 -o "$1" -g "$1" "$DATA"
    if [[ ! -e $ETC/config.yaml ]]; then
        first_config > "$ETC/config.yaml.new"
        chown "root:llama-swap-admin" "$ETC/config.yaml.new"
        chmod 0640 "$ETC/config.yaml.new"
        mv "$ETC/config.yaml.new" "$ETC/config.yaml"
        note "a configuration without models was written to $ETC/config.yaml"
    fi
}

switch_router() {  # $1 = folder with the new llama-swap and llama-swap.service
    local answer running=false
    if cmp -s "$1/llama-swap" "$BIN" && cmp -s "$1/llama-swap.service" "$UNIT"; then
        systemctl enable --now llama-swap || die "the router could not be started"
        answers || die "the router does not answer; look at: journalctl -u llama-swap -n 50 --no-pager"
        note "the router is up to date and answers"
        return 0
    fi
    if systemctl is-active --quiet llama-swap; then
        running=true
        printf 'The router restarts: the loaded model leaves the memory and running answers are cut. Type "yes" to continue: '
        read -r answer || answer=""
        [[ $answer == yes ]] || die "not confirmed; nothing changed"
    fi
    trap '' INT TERM HUP  # from here to the verdict nothing may stop halfway
    mkdir "$1/previous"
    if [[ -e $BIN ]]; then cp -p "$BIN" "$1/previous/"; fi
    if [[ -e $UNIT ]]; then cp -p "$UNIT" "$1/previous/"; fi
    put_router "$1"
    if answers; then note "the router answers"; return 0; fi
    say "install-router: the new router does not answer; look at: journalctl -u llama-swap -n 50 --no-pager"
    [[ -e $1/previous/llama-swap && -e $1/previous/llama-swap.service ]] || die "there is none before it to go back to"
    put_router "$1/previous"
    if [[ $running == true ]] && ! answers; then die "the router before is back, but does not answer either"; fi
    die "the router before is back"
}

put_router() {  # $1 = folder
    install -m 0755 "$1/llama-swap" "$BIN.new" && mv -f "$BIN.new" "$BIN"
    install -m 0644 "$1/llama-swap.service" "$UNIT.new" && mv -f "$UNIT.new" "$UNIT"
    systemctl daemon-reload
    systemctl enable llama-swap
    systemctl restart llama-swap || true  # answers() judges
}

put_sweep() {  # $1 = folder with sweep.py and its two units
    install -m 0755 "$1/sweep.py" "$SWEEP"
    install -m 0644 "$1/llama-swap-sweep.service" "$1/llama-swap-sweep.timer" "$(dirname "$UNIT")"
    systemctl daemon-reload
    systemctl enable --now llama-swap-sweep.timer
    systemctl start llama-swap-sweep.service \
        || die "the router is installed, but its sweep does not run; look at: journalctl -u llama-swap-sweep -n 50 --no-pager"
    note "leftovers of a crashed model are now ended within a minute"
}

main() {
    [[ $EUID -eq 0 ]] || die "run it with sudo"
    [[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] || die "usage: sudo deploy/install-router.sh <full 40-character commit sha>"
    local sha="$1" user name
    OWNER="$(stat -c %U "$REPO")"
    [[ $OWNER != root ]] || die "$REPO belongs to root; run the developer's checkout"
    exec 9>"$LOCK"
    flock -n 9 || die "another install is running"
    trap '[[ -z $SRC ]] || rm -rf "$SRC"' EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    trap 'exit 129' HUP  # a dropped terminal

    step "Source: commit $sha, exported by $OWNER"
    as_owner git -C "$REPO" cat-file -e "$sha^{commit}" || die "$sha is not a commit in $REPO"
    as_owner git -C "$REPO" show "$sha:deploy/install-router.sh" | cmp -s - "$SCRIPT" \
        || die "this script differs from deploy/install-router.sh in $sha; run the committed version"
    SRC="$(mktemp -d)"
    chmod 0711 "$SRC"  # the router's own account tries the new binary on the configuration below
    as_owner git -C "$REPO" show "$sha:llama-swap.service" > "$SRC/llama-swap.service"
    for name in sweep.py systemd/llama-swap-sweep.service systemd/llama-swap-sweep.timer; do
        as_owner git -C "$REPO" show "$sha:deploy/$name" > "$SRC/${name##*/}"
    done
    user="$(sed -n 's/^User=//p' "$SRC/llama-swap.service")"
    id "$user" >/dev/null 2>&1 || die "the router runs as $user, and there is no such account"

    step "llama-swap v$VERSION (hash-pinned)"
    fetch_binary "$SRC/llama-swap"

    step "Folders and configuration"
    prepare "$user"
    runuser -u "$user" -g llama-swap-admin -- "$SRC/llama-swap" -config "$ETC/config.yaml" -validate \
        || die "this llama-swap does not accept $ETC/config.yaml; the installed one is unchanged"

    step "Switch"
    switch_router "$SRC"

    step "Sweep"
    put_sweep "$SRC"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
