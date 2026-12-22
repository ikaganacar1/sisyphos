#!/usr/bin/env bash
# Install or update the SearXNG container behind the gateway's web search (P2 E10):
#   sudo deploy/install-searxng.sh
# Idempotent and independent of the repository: the settings and the pinned image digest live in this script. An
# existing secret_key is kept; the container is recreated only when the settings or the `docker run` arguments change.
# The old container and settings stay available until the new container answers: on a failed health check, and on
# INT or TERM during one, the old ones are put back. An interrupted run is judged by the next run the same way: a
# leftover new container must pass the health check before the old one is dropped.
set -euo pipefail
umask 022
cd /

IMAGE=searxng/searxng@sha256:2b47da01dfc34514f5ccd2f1e20e0577393ab357647e1aeeef3154b8b34275e7
NAME=sisyphos-searxng
DIR=/etc/sisyphos/searxng
PORT=127.0.0.1:8890
HEALTH_SECONDS=60  # the health check deadline
HEALTH_SLEEP=2     # pause between health probes
SEARXNG_ID=977  # uid and gid of the image's `searxng` user (measured)

step() { printf '\n== %s\n' "$*"; }
die() { printf 'install-searxng: %s\n' "$*" >&2; exit 1; }

write_settings() {  # $1 = secret_key; the file is created under umask 077, then handed to the container's group
    (
        umask 077
        cat > "$DIR/settings.yml.new" <<YAML
use_default_settings:
  engines:
    keep_only: [duckduckgo, yahoo, yandex]
engines:
  - name: yahoo
    disabled: false
  - name: yandex
    disabled: false
general:
  instance_name: sisyphos
  contact_url: "https://github.com/ikaganacar1/sisyphos"
server:
  secret_key: "$1"
  limiter: false
  image_proxy: false
search:
  formats: [html, json]
  safe_search: 0
outgoing:
  request_timeout: 4.0
YAML
    )
    chown "root:$SEARXNG_ID" "$DIR/settings.yml.new"
    chmod 0640 "$DIR/settings.yml.new"
    mv -f "$DIR/settings.yml.new" "$DIR/settings.yml"
}

check_answer() {  # stdin: SearXNG's JSON answer; succeeds when it has a `results` list, and reports what it saw
    python3 -I -c '
import json, sys
try:
    data = json.load(sys.stdin)
except ValueError:
    sys.exit(1)  # not up yet: an empty or partial answer
if not isinstance(data, dict) or not isinstance(data.get("results"), list):
    sys.exit(1)
print("results: %d, unresponsive_engines: %s" % (len(data["results"]), data.get("unresponsive_engines", [])))
if not data["results"]:
    print("warning: the answer has no results (engines may be blocked or rate limited)", file=sys.stderr)
'
}

wait_healthy() {  # succeeds once SearXNG answers with a results list; gives up after an absolute 60 s deadline
    local deadline=$((SECONDS + HEALTH_SECONDS)) left
    while ((SECONDS < deadline)); do
        left=$((deadline - SECONDS))
        if curl -fsS --connect-timeout 2 --max-time $((left < 8 ? left : 8)) \
                "http://$PORT/search?q=test&format=json" 2>/dev/null | check_answer; then
            return 0
        fi
        sleep "$HEALTH_SLEEP"
    done
    return 1
}

recover_leftovers() {  # an interrupted run left $NAME-prev (and maybe settings.yml.prev) behind
    if docker inspect "$NAME-prev" >/dev/null 2>&1; then
        if [[ "$(docker inspect --format '{{ .State.Running }}' "$NAME" 2>/dev/null || true)" == true ]] \
                && wait_healthy; then
            docker rm -f "$NAME-prev" >/dev/null   # the new one came up and answers: the old one is not needed
        else                                      # the new one is missing, dead or unhealthy: the old one was the last good
            rollback
            echo "install-searxng: restored $NAME left from an interrupted run" >&2
        fi
    fi
    rm -f "$DIR/settings.yml.prev"
}

rollback() {  # the new container failed: remove it, then bring the old container and settings back
    docker logs --tail 50 "$NAME" >&2 || true
    docker rm -f "$NAME" >/dev/null 2>&1 || true
    if [[ -f $DIR/settings.yml.prev ]]; then mv -f "$DIR/settings.yml.prev" "$DIR/settings.yml"; fi
    if docker inspect "$NAME-prev" >/dev/null 2>&1; then
        docker rename "$NAME-prev" "$NAME"
        docker start "$NAME" >/dev/null
        echo "install-searxng: the previous $NAME is running again" >&2
    fi
}

PENDING=false  # a new container replaced the old one and has not passed the health check yet

on_signal() {  # $1 = exit status
    trap - INT TERM
    if [[ $PENDING == true ]]; then
        echo "install-searxng: interrupted before the health check passed; putting the old container back" >&2
        rollback
    fi
    exit "$1"
}

require_root() { [[ $EUID -eq 0 ]] || die "run it with sudo"; }

main() {
    require_root
    trap 'on_signal 130' INT
    trap 'on_signal 143' TERM
    [[ $# -eq 0 ]] || die "usage: sudo deploy/install-searxng.sh"
    local secret="" want current running replaced=false

    step "Settings in $DIR"
    install -d -o root -g "$SEARXNG_ID" -m 0750 "$DIR"
    recover_leftovers
    if [[ -f $DIR/settings.yml ]]; then
        secret="$(grep -oE 'secret_key: "[0-9a-f]{64}"' "$DIR/settings.yml" | grep -oE '[0-9a-f]{64}' | head -n 1)" \
            || true
    fi
    if [[ -z $secret ]]; then secret="$(openssl rand -hex 32)"; fi
    if [[ -f $DIR/settings.yml ]]; then cp -p "$DIR/settings.yml" "$DIR/settings.yml.prev"; fi
    write_settings "$secret"

    step "Container $NAME"
    docker pull "$IMAGE"
    local -a RUN_ARGS=(--restart unless-stopped -p "$PORT:8080" --user "$SEARXNG_ID:$SEARXNG_ID"
                       -e FORCE_OWNERSHIP=false --cap-drop ALL --security-opt no-new-privileges
                       --log-opt max-size=10m --log-opt max-file=3 --pids-limit 256 --memory 1g
                       -v "$DIR:/etc/searxng:ro" "$IMAGE")
    want="$({ cat "$DIR/settings.yml"; printf '%s\n' "${RUN_ARGS[@]}"; } | sha256sum | cut -d' ' -f1)"
    current="$(docker inspect --format '{{ index .Config.Labels "sisyphos.want" }}' "$NAME" 2>/dev/null || true)"
    running="$(docker inspect --format '{{ .State.Running }}' "$NAME" 2>/dev/null || true)"
    if [[ $current == "$want" && $running == true ]]; then
        echo "unchanged: $NAME already runs this configuration"
    else
        if [[ $running == true ]]; then
            docker rename "$NAME" "$NAME-prev"
            docker stop "$NAME-prev" >/dev/null
        else
            docker rm -f "$NAME" >/dev/null 2>&1 || true
        fi
        replaced=true
        PENDING=true
        if ! docker run -d --name "$NAME" --label "sisyphos.want=$want" "${RUN_ARGS[@]}"; then
            rollback
            die "docker run failed; rolled back"
        fi
    fi

    step "Health check (up to 60 s)"
    if ! wait_healthy; then
        if [[ $replaced == true ]]; then
            rollback
            die "SearXNG did not return a JSON answer with a results list within 60 s; rolled back"
        fi
        rm -f "$DIR/settings.yml.prev"   # the settings did not change: the backup is a stale copy
        die "the running $NAME (unchanged) does not answer with a results list; left as it is"
    fi
    PENDING=false
    echo "SearXNG answers on http://$PORT"
    docker rm -f "$NAME-prev" >/dev/null 2>&1 || true
    rm -f "$DIR/settings.yml.prev"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
