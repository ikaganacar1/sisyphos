#!/usr/bin/env bash
# Install or upgrade sisyphos-speech, the local recogniser and voices behind the gateway (voice design §3.2):
#   sudo deploy/install-speech.sh <full 40-character commit sha>
# Separate from the gateway's installer: a speech model that does not work never stops the gateway. Trust model as there:
# the checkout's owner is trusted, root runs nothing inside the checkout. Packages are pinned by speech/requirements.lock
# and models by speech/files.lock (about 2 GB on the first install). The new release has to speak a sentence and write it
# down again; if it cannot, the one before is put back. To go back later, run the older commit's own installer.
set -euo pipefail
umask 022

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/$(basename "${BASH_SOURCE[0]}")"
REPO="$(dirname "$(dirname "$SCRIPT")")"
cd /

PREFIX=/opt/sisyphos-speech
UNIT_DIR=/etc/systemd/system
UNITS=(sisyphos-speech.socket sisyphos-speech.service)
SOCKET=/run/sisyphos-speech/speech.sock
LOCK=/run/sisyphos-speech-install.lock
SRC=""

say() { printf '%s\n' "$*" >&2 || true; }
note() { printf '%s\n' "$*" || true; }
step() { printf '\n== %s\n' "$*" || true; }
die() { say "install-speech: $*"; exit 1; }
as_owner() { runuser -u "$OWNER" -- env -i PATH=/usr/bin:/bin LC_ALL=C.UTF-8 GIT_NO_REPLACE_OBJECTS=1 "$@"; }

fetch_files() {  # $1 = files.lock, $2 = folder: every file with its pinned hash; what is there already is checked too
    local digest place address
    while read -r digest place address; do
        [[ -n $digest && $digest != \#* ]] || continue
        [[ $digest =~ ^[0-9a-f]{64}$ && $place != /* && $place != *..* && $address == https://* ]] \
            || die "files.lock has a line it must not have: $place"
        if [[ -f $2/$place ]] && sha256sum --status -c <<<"$digest  $2/$place"; then continue; fi
        note "  $place"
        install -d -m 0755 "$(dirname "$2/$place")"
        curl -fsSL --proto =https --proto-redir =https --retry 5 -o "$2/$place.part" "$address" \
            || die "could not download $place"
        sha256sum --status -c <<<"$digest  $2/$place.part" || { rm -f "$2/$place.part"; die "$place is not the pinned file"; }
        mv -f "$2/$place.part" "$2/$place"
    done < "$1"
}

activate() {  # $1 = releases/<sha>: its units and code become the installed ones
    local name
    for name in "${UNITS[@]}"; do install -m 0644 "$PREFIX/$1/units/$name" "$UNIT_DIR/$name" || return 1; done
    ln -sfn "$1" "$PREFIX/current.new" && mv -T "$PREFIX/current.new" "$PREFIX/current" || return 1
    systemctl daemon-reload || return 1
    systemctl stop sisyphos-speech.service || return 1  # the socket would keep handing requests to the old one
    systemctl enable sisyphos-speech.socket && systemctl restart sisyphos-speech.socket
}

works() { "$PREFIX/current/bin/python" -I "$PREFIX/current/check.py" "$SOCKET"; }

switch_release() {  # $1 = releases/<sha>
    local previous
    previous="$(readlink "$PREFIX/current" 2>/dev/null || true)"
    if activate "$1" && works; then
        clean_up "$1" "$previous"
        return 0
    fi
    say "install-speech: $1 does not work; look at: journalctl -u sisyphos-speech -n 50 --no-pager"
    if [[ -n $previous && $previous != "$1" ]] && activate "$previous"; then
        die "the release before ($previous) is back"
    fi
    systemctl disable --now sisyphos-speech.socket || true
    die "speech is switched off; the gateway is not affected"
}

clean_up() {  # keep this release and the one before, and the files they use
    local entry used
    used="$(readlink "$PREFIX/$1/files"; if [[ -n $2 ]]; then readlink "$PREFIX/$2/files" || true; fi)"
    for entry in "$PREFIX"/releases/*; do
        [[ releases/${entry##*/} == "$1" || releases/${entry##*/} == "$2" ]] || rm -rf "$entry"
    done
    for entry in "$PREFIX"/files/*; do
        grep -qxF "$entry" <<<"$used" || rm -rf "$entry"
    done
}

main() {
    [[ $EUID -eq 0 ]] || die "run it with sudo"
    [[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] || die "usage: sudo deploy/install-speech.sh <full 40-character commit sha>"
    local sha="$1" target files name
    OWNER="$(stat -c %U "$REPO")"
    [[ $OWNER != root ]] || die "$REPO belongs to root; run the developer's checkout"
    id sisyphos >/dev/null 2>&1 || die "install the gateway first"
    exec 9>"$LOCK"
    flock -n 9 || die "another install is running"
    trap '[[ -z $SRC ]] || rm -rf "$SRC"' EXIT

    step "Source: commit $sha, exported by $OWNER"
    as_owner git -C "$REPO" cat-file -e "$sha^{commit}" || die "$sha is not a commit in $REPO"
    as_owner git -C "$REPO" show "$sha:deploy/install-speech.sh" | cmp -s - "$SCRIPT" \
        || die "this script differs from deploy/install-speech.sh in $sha; run the committed version"
    SRC="$(mktemp -d)"
    as_owner git -C "$REPO" archive --format=tar "$sha" speech deploy \
        | tar -x --no-same-owner --no-same-permissions -C "$SRC"
    if find "$SRC" ! -type f ! -type d -print -quit | grep -q .; then die "the exported tree contains links or special files"; fi

    step "System user"
    id sisyphos-speech >/dev/null 2>&1 \
        || useradd --system --user-group --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin sisyphos-speech
    install -d -m 0755 "$PREFIX" "$PREFIX/releases" "$PREFIX/files"

    step "Models (hash-pinned)"
    files="$PREFIX/files/$(sha256sum "$SRC/speech/files.lock" | cut -c1-16)"
    fetch_files "$SRC/speech/files.lock" "$files"

    step "Release $sha (hash-pinned wheels)"
    target="$PREFIX/releases/$sha"
    if [[ ! -f $target/.complete ]]; then
        rm -rf "$target"
        /usr/bin/python3 -I -m venv "$target"
        "$target/bin/python" -I -m pip install --quiet --no-input --require-virtualenv --only-binary=:all: \
            --require-hashes -r "$SRC/speech/requirements.lock"
        "$target/bin/python" -I -m pip check
        install -m 0644 "$SRC/speech/speech.py" "$SRC/speech/check.py" "$target/"
        install -d -m 0755 "$target/units"
        for name in "${UNITS[@]}"; do install -m 0644 "$SRC/deploy/systemd/$name" "$target/units/$name"; done
        ln -s "$files" "$target/files"
        touch "$target/.complete"
    fi

    step "Switch to release $sha, then speak and listen"
    switch_release "releases/$sha"
    note ""
    note "Installed speech $sha."
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
