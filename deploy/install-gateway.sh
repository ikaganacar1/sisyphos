#!/usr/bin/env bash
# Install or upgrade sisyphos-gateway and its nginx edge (spec §13, P1b D1-D4, D9-D10, Task 8 amendments):
#   sudo deploy/install-gateway.sh <full 40-character commit sha>
#
# Trust model: the checkout's owner is trusted as root-equivalent (a sudoer, and root installs and runs the code they
# commit); a compromised owner account is out of scope. What this script guarantees is narrower:
# - root never runs git or Python inside the checkout, so repository configuration cannot execute as root;
# - it installs exactly the named commit, exported by the owner with `git archive`, and refuses links or special
#   files in that export;
# - it refuses to run if it differs from the committed copy of itself (an accidental local edit);
# - nothing live changes until the release venv, the PKI and the staged edge configuration have all been checked.
# The files of the release being replaced are kept in /opt/sisyphos-gateway/rollback. It never touches the firewall,
# containers or the 25565 listener: the cutover is a separate, explicit step.
set -euo pipefail
umask 022

SCRIPT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/$(basename "${BASH_SOURCE[0]}")"
REPO="$(dirname "$(dirname "$SCRIPT")")"
cd /

PREFIX=/opt/sisyphos-gateway
ETC=/etc/sisyphos
STATE=/var/lib/sisyphos-gateway
LOCK=/run/sisyphos-install.lock  # /run is root-only; /run/lock is world-writable
SRC=""

step() { printf '\n== %s\n' "$*"; }
die() { printf 'install-gateway: %s\n' "$*" >&2; exit 1; }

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

main() {
    [[ $EUID -eq 0 ]] || die "run it with sudo"
    [[ $# -eq 1 && $1 =~ ^[0-9a-f]{40}$ ]] || die "usage: sudo deploy/install-gateway.sh <full 40-character commit sha>"
    local sha="$1"
    OWNER="$(stat -c %U "$REPO")"
    [[ $OWNER != root ]] || die "$REPO belongs to root; run the developer's checkout"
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
    trap 'rm -rf "$SRC"' EXIT
    as_owner git -C "$REPO" archive --format=tar "$sha" gateway deploy \
        | tar -x --no-same-owner --no-same-permissions -C "$SRC"
    if find "$SRC" ! -type f ! -type d -print -quit | grep -q .; then
        die "the exported tree contains links or special files"
    fi

    step "System user"
    if ! id sisyphos >/dev/null 2>&1; then
        useradd --system --user-group --home-dir "$STATE" --no-create-home --shell /usr/sbin/nologin sisyphos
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
    local name file previous
    previous="$(readlink "$PREFIX/current" 2>/dev/null || true)"
    if [[ -n $previous && $previous != "releases/$sha" ]]; then
        # Keep what the replaced release ran with; a re-install of the same release keeps the older bundle.
        rm -rf "$PREFIX/rollback.new"
        install -d -m 0700 "$PREFIX/rollback.new"
        printf '%s\n' "$previous" > "$PREFIX/rollback.new/release"
        for file in "$ETC/host.env" "$ETC/capabilities.yaml" "$ETC/edge/nginx.conf" \
                    /etc/systemd/system/sisyphos-gateway.service /etc/systemd/system/sisyphos-edge.service \
                    /etc/logrotate.d/sisyphos-edge; do
            if [[ -e $file ]]; then cp -p "$file" "$PREFIX/rollback.new/"; fi
        done
        rm -rf "$PREFIX/rollback"
        mv -T "$PREFIX/rollback.new" "$PREFIX/rollback"
    fi
    for name in host.env capabilities.yaml edge/nginx.conf; do
        mv -f "$ETC/$name.new" "$ETC/$name"
    done
    ln -sfn "releases/$sha" "$PREFIX/current.new"
    mv -T "$PREFIX/current.new" "$PREFIX/current"
    ln -sfn "$PREFIX/current/bin/sisyphos-pair" /usr/local/sbin/sisyphos-pair
    install -m 0644 "$SRC/deploy/systemd/sisyphos-gateway.service" "$SRC/deploy/systemd/sisyphos-edge.service" \
        /etc/systemd/system/
    install -m 0644 "$SRC/deploy/logrotate/sisyphos-edge" /etc/logrotate.d/sisyphos-edge
    systemctl daemon-reload
    if systemctl is-active --quiet sisyphos-gateway; then systemctl restart sisyphos-gateway; fi
    if systemctl is-active --quiet sisyphos-edge; then systemctl reload sisyphos-edge; fi

    printf '\nInstalled release %s (previous: %s).\n' "$sha" "${previous:-none}"
    printf 'Rollback: copy the files in %s/rollback back to their places, point %s/current at the release named in\n' \
        "$PREFIX" "$PREFIX"
    printf '%s/rollback/release, then systemctl daemon-reload, restart sisyphos-gateway, reload sisyphos-edge.\n' \
        "$PREFIX"
}

main "$@"; exit $?
