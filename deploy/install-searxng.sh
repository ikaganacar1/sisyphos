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
LOCK=/run/sisyphos-searxng-install.lock  # /run is root-only
SEARXNG_ID=977  # uid and gid of the image's `searxng` user (measured)

say() { printf '%s\n' "$*" >&2 || true; }   # messages never stop a rollback: a dead terminal makes printf fail
note() { printf '%s\n' "$*" || true; }
step() { printf '\n== %s\n' "$*" || true; }
die() { say "install-searxng: $*"; exit 1; }

write_settings() {  # $1 = secret_key; staged beside the live file (the live one stays until the cutover)
    (
        umask 077
        cat > "$DIR/settings.yml.stage" <<YAML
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
    chown "root:$SEARXNG_ID" "$DIR/settings.yml.stage"
    chmod 0640 "$DIR/settings.yml.stage"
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
            say "install-searxng: restored $NAME left from an interrupted run"
        fi
    fi
    rm -f "$DIR/settings.yml.prev"
}

WANT=""        # the label of the container this run creates
PENDING=false  # the swap has begun and the new container has not passed the health check yet
RESTORED=""    # after a rollback: "answers", "silent" (restored but not answering) or "none" (nothing to restore)

set_traps() {  # HUP is a dropped terminal (ssh): it is handled like INT and TERM
    trap 'on_signal 130' INT
    trap 'on_signal 143' TERM
    trap 'on_signal 129' HUP
    trap on_exit EXIT
}

rollback() {  # bring the old container and settings back; nothing may interrupt it, or both containers could be lost
    trap '' INT TERM HUP
    PENDING=false
    docker logs --tail 50 "$NAME" >&2 || true
    if docker inspect "$NAME-prev" >/dev/null 2>&1; then
        docker rm -f "$NAME" >/dev/null 2>&1 || true   # the new one (or nothing, if the swap had just begun)
        if [[ -f $DIR/settings.yml.prev ]]; then mv -f "$DIR/settings.yml.prev" "$DIR/settings.yml"; fi
        docker rename "$NAME-prev" "$NAME"
        if docker start "$NAME" >/dev/null; then RESTORED=silent; else
            RESTORED=failed
            say "install-searxng: docker start of the previous $NAME FAILED"
        fi
    else
        # No old container was set aside: $NAME is either the new one (remove it) or, if the swap had not begun, the
        # old one that still runs (leave it).
        if [[ -n $WANT && "$(docker inspect --format '{{ index .Config.Labels "sisyphos.want" }}' "$NAME" \
                2>/dev/null || true)" == "$WANT" ]]; then
            docker rm -f "$NAME" >/dev/null 2>&1 || true
        fi
        if [[ -f $DIR/settings.yml.prev ]]; then mv -f "$DIR/settings.yml.prev" "$DIR/settings.yml"; fi
        RESTORED=none
    fi
    set_traps  # the restore is done: from here a signal may end the run
    if [[ $RESTORED == silent ]]; then
        # Judge the restored container the way a new one is judged: it must really answer.
        if wait_healthy; then
            RESTORED=answers
            say "install-searxng: the previous $NAME is running again and answers"
        else
            say "install-searxng: the previous $NAME was started again but DOES NOT ANSWER with a results list (journalctl or docker logs $NAME)"
        fi
    fi
}

restored_note() {  # what to add to a message after a rollback, honestly
    case $RESTORED in
        answers) printf 'the previous container answers again' ;;
        silent) printf 'the previous container was restored but DOES NOT ANSWER' ;;
        failed) printf 'the previous container was restored but COULD NOT BE STARTED' ;;
        *) printf 'there was no previous container to restore' ;;
    esac
}

on_exit() {  # an ordinary shell error after the cutover began (set -e) must restore too
    local result=$?
    rm -f "$DIR/settings.yml.stage"  # a staged file that never became live
    if [[ $PENDING == true && $result -ne 0 ]]; then
        say "install-searxng: failed after the swap began; putting the old container and settings back"
        rollback
    fi
    exit "$result"
}

on_signal() {  # $1 = exit status; a second signal while this runs is ignored
    trap '' INT TERM HUP
    if [[ $1 == 129 ]]; then exec >/dev/null 2>&1; fi
    if [[ $PENDING == true ]]; then
        say "install-searxng: interrupted before the health check passed; putting the old container back"
        rollback
    fi
    exit "$1"
}

require_root() { [[ $EUID -eq 0 ]] || die "run it with sudo"; }

main() {
    require_root
    [[ $# -eq 0 ]] || die "usage: sudo deploy/install-searxng.sh"
    exec 9>"$LOCK"
    flock -n 9 || die "another install is running"
    set_traps  # only now: the loser of the lock must not clean up the winner's staged settings
    local secret="" want current running replaced=false

    step "Settings in $DIR"
    install -d -o root -g "$SEARXNG_ID" -m 0750 "$DIR"
    recover_leftovers
    if [[ -f $DIR/settings.yml ]]; then
        secret="$(grep -oE 'secret_key: "[0-9a-f]{64}"' "$DIR/settings.yml" | grep -oE '[0-9a-f]{64}' | head -n 1)" \
            || true
    fi
    if [[ -z $secret ]]; then secret="$(openssl rand -hex 32)"; fi
    write_settings "$secret"   # staged beside the live file: nothing live changes before the pull has worked

    step "Container $NAME"
    if ! docker pull "$IMAGE"; then
        rm -f "$DIR/settings.yml.stage"
        die "docker pull failed; nothing was changed"
    fi
    local -a RUN_ARGS=(--restart unless-stopped -p "$PORT:8080" --user "$SEARXNG_ID:$SEARXNG_ID"
                       -e FORCE_OWNERSHIP=false --cap-drop ALL --security-opt no-new-privileges
                       --log-opt max-size=10m --log-opt max-file=3 --pids-limit 256 --memory 1g
                       -v "$DIR:/etc/searxng:ro" "$IMAGE")
    want="$({ cat "$DIR/settings.yml.stage"; printf '%s\n' "${RUN_ARGS[@]}"; } | sha256sum | cut -d' ' -f1)"
    WANT="$want"
    current="$(docker inspect --format '{{ index .Config.Labels "sisyphos.want" }}' "$NAME" 2>/dev/null || true)"
    running="$(docker inspect --format '{{ .State.Running }}' "$NAME" 2>/dev/null || true)"
    if [[ $current == "$want" && $running == true ]]; then
        rm -f "$DIR/settings.yml.stage"
        note "unchanged: $NAME already runs this configuration"
    else
        # The protected cutover: from here every failure (a signal, a shell error, a bad health check) goes through
        # rollback, which needs settings.yml.prev and, if it was set aside, $NAME-prev.
        PENDING=true
        if [[ -f $DIR/settings.yml ]]; then cp -p "$DIR/settings.yml" "$DIR/settings.yml.prev"; fi
        mv -f "$DIR/settings.yml.stage" "$DIR/settings.yml"
        if [[ $running == true ]]; then
            docker rename "$NAME" "$NAME-prev"
            docker stop "$NAME-prev" >/dev/null
        else
            docker rm -f "$NAME" >/dev/null 2>&1 || true
        fi
        replaced=true
        if ! docker run -d --name "$NAME" --label "sisyphos.want=$want" "${RUN_ARGS[@]}"; then
            rollback
            die "docker run failed; rolled back, $(restored_note)"
        fi
    fi

    step "Health check (up to 60 s)"
    if ! wait_healthy; then
        if [[ $replaced == true ]]; then
            rollback
            die "SearXNG did not return a JSON answer with a results list within 60 s; rolled back, $(restored_note)"
        fi
        rm -f "$DIR/settings.yml.prev"   # the settings did not change: the backup is a stale copy
        die "the running $NAME (unchanged) does not answer with a results list; left as it is"
    fi
    PENDING=false
    note "SearXNG answers on http://$PORT"
    docker rm -f "$NAME-prev" >/dev/null 2>&1 || true
    rm -f "$DIR/settings.yml.prev"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
