#!/usr/bin/env bash
# Install or upgrade sisyphos-gateway and its nginx edge (spec §13, P1b D1-D4, D9-D10). From the repository:
#   sudo deploy/install-gateway.sh
# Installs only the committed tree (git archive of HEAD) into a new release venv, then switches
# /opt/sisyphos-gateway/current. It never touches the firewall, containers or the 25565 listener:
# the cutover is a separate, explicit step.
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PREFIX=/opt/sisyphos-gateway
ETC=/etc/sisyphos
STATE=/var/lib/sisyphos-gateway

step() { printf '\n== %s\n' "$*"; }
die() { printf 'install-gateway: %s\n' "$*" >&2; exit 1; }

read_ip() {  # KEY from deploy/host.env as data, never as shell; must be an IP address
    local value
    value="$(grep -E "^$1=" "$REPO/deploy/host.env" | tail -n 1 | cut -d= -f2- | tr -d '"[:space:]')"
    python3 -c 'import ipaddress, sys; ipaddress.ip_address(sys.argv[1])' "$value" 2>/dev/null \
        || die "$1 in deploy/host.env is not an IP address"
    printf '%s' "$value"
}

[[ $EUID -eq 0 ]] || die "run it with sudo"
[[ -f "$REPO/deploy/host.env" ]] || die "create deploy/host.env from deploy/host.env.example first"
PUBLIC_IP="$(read_ip PUBLIC_IP)"
LAN_IP="$(read_ip LAN_IP)"
GIT=(git -C "$REPO" -c safe.directory="$REPO")
[[ -z "$("${GIT[@]}" status --porcelain -- gateway deploy)" ]] \
    || die "gateway/ or deploy/ has uncommitted changes; install only a reviewed, committed tree"
RELEASE="$("${GIT[@]}" rev-parse --short=12 HEAD)"
SRC="$(mktemp -d)"
trap 'rm -rf "$SRC"' EXIT
git -C "$REPO" -c safe.directory="$REPO" archive HEAD gateway deploy | tar -x -C "$SRC"

step "System user"
if ! id sisyphos >/dev/null 2>&1; then
    useradd --system --user-group --home-dir "$STATE" --no-create-home --shell /usr/sbin/nologin sisyphos
fi

step "Directories and host settings"
install -d -m 0755 "$ETC" "$ETC/edge" "$PREFIX" "$PREFIX/releases"
install -d -m 0700 -o sisyphos -g sisyphos "$STATE"
printf 'PUBLIC_IP=%s\nLAN_IP=%s\n' "$PUBLIC_IP" "$LAN_IP" > "$ETC/host.env.new"
chmod 0600 "$ETC/host.env.new" && mv "$ETC/host.env.new" "$ETC/host.env"
install -m 0644 "$SRC/gateway/capabilities.yaml" "$ETC/capabilities.yaml"

step "Release $RELEASE (locked versions)"
TARGET="$PREFIX/releases/$RELEASE"
if [[ ! -f "$TARGET/.complete" ]]; then
    rm -rf "$TARGET"
    python3 -m venv "$TARGET"
    "$TARGET/bin/pip" install --quiet --require-virtualenv -r "$SRC/gateway/requirements.lock"
    "$TARGET/bin/pip" install --quiet --require-virtualenv --no-deps --no-build-isolation "$SRC/gateway"
    "$TARGET/bin/pip" check
    "$TARGET/bin/python" -c "import sisyphos_gateway.api, sisyphos_gateway.pair, sisyphos_gateway.edge"
    touch "$TARGET/.complete"
fi
PREVIOUS="$(readlink "$PREFIX/current" 2>/dev/null || true)"
ln -sfn "releases/$RELEASE" "$PREFIX/current.new"
mv -T "$PREFIX/current.new" "$PREFIX/current"
ln -sfn "$PREFIX/current/bin/sisyphos-pair" /usr/local/sbin/sisyphos-pair
echo "current -> releases/$RELEASE (previous: ${PREVIOUS:-none})"

step "PKI (created once; a broken PKI stops here)"
"$PREFIX/current/bin/sisyphos-pair" init

step "Edge configuration"
"$PREFIX/current/bin/python" -m sisyphos_gateway.edge --template "$SRC/deploy/edge/nginx.conf.template" \
    --out "$ETC/edge/nginx.conf" \
    --set "USER_LINE=user www-data sisyphos;" \
    --set RUN_DIR=/run/sisyphos-edge \
    --set LOG_DIR=/var/log/sisyphos-edge \
    --set LISTEN=25565 \
    --set GATEWAY_SOCKET=/run/sisyphos-gateway/gateway.sock \
    --set "SERVER_CHAIN=$ETC/pki/server-chain.crt" \
    --set "SERVER_KEY=$ETC/pki/server.key" \
    --set "DEVICE_CA=$ETC/pki/device-ca.crt"
install -d -m 0755 /run/sisyphos-edge /var/log/sisyphos-edge
nginx -t -q -e /var/log/sisyphos-edge/error.log -c "$ETC/edge/nginx.conf"

step "systemd units"
install -m 0644 "$SRC/deploy/systemd/sisyphos-gateway.service" "$SRC/deploy/systemd/sisyphos-edge.service" \
    /etc/systemd/system/
systemctl daemon-reload
if systemctl is-active --quiet sisyphos-gateway; then systemctl restart sisyphos-gateway; fi
if systemctl is-active --quiet sisyphos-edge; then systemctl reload sisyphos-edge; fi

printf '\nInstalled release %s. Rollback: point %s/current at the previous release and restart.\n' \
    "$RELEASE" "$PREFIX"
