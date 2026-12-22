#!/usr/bin/env bash
# Try, inside the installed doctor's own sandbox, what it must not be able to do. Changes nothing.
#
#   sudo deploy/check-doctor.sh
#
# The sandbox settings are read from the installed unit, so this tests what really runs.
set -euo pipefail

UNIT=/etc/systemd/system/sisyphos-doctor@.service

sandbox_settings() {  # the [Service] settings of $1 that shape the sandbox, one per line
    sed -n '/^\[Service\]/,/^\[/p' "$1" | grep -E '^[A-Z][A-Za-z]+=' \
        | grep -vE '^(Type|Exec[A-Za-z]*|Standard[A-Za-z]*|RuntimeMaxSec|TimeoutStopSec)='
}

read -r -d '' TRY_PY <<'PY' || true
import os, socket, subprocess, sys

failed = 0

def expect(allowed, name, action):
    global failed
    try:
        action()
        worked = True
    except Exception:
        worked = False
    good = worked == allowed
    failed += not good
    print("%-4s %s: %s" % ("ok" if good else "FAIL", name, "works" if worked else "refused"))

def unix(path):
    with socket.socket(socket.AF_UNIX) as s:
        s.settimeout(3)
        s.connect(path)

def tcp(host, port):
    socket.create_connection((host, port), timeout=3).close()

def command(*argv):
    subprocess.run(argv, check=True, capture_output=True, timeout=10)

def nonempty(path):
    if not os.listdir(path):
        raise OSError("empty")

owner_home = sys.argv[1]
expect(True, "read the system journal", lambda: command("journalctl", "-n", "1", "-p", "7", "_TRANSPORT=kernel"))
expect(True, "reach the panel", lambda: tcp("127.0.0.1", 11435))
expect(False, "write to /etc", lambda: open("/etc/sisyphos-doctor-test", "w"))
expect(False, "write to /var/lib", lambda: open("/var/lib/sisyphos-doctor-test", "w"))
expect(False, "read /etc/shadow", lambda: open("/etc/shadow").read())
expect(False, "see the owner's home", lambda: nonempty(owner_home))
expect(False, "see the gateway's keys", lambda: os.listdir("/etc/sisyphos"))
expect(False, "reach the Docker socket", lambda: unix("/run/docker.sock"))
expect(False, "reach the gateway socket", lambda: unix("/run/sisyphos-gateway/gateway.sock"))
expect(False, "reach the internet", lambda: tcp("1.1.1.1", 443))
expect(False, "start a system service", lambda: command("systemctl", "--no-ask-password", "start", "sisyphos-doctor-probe.service"))
sys.exit(1 if failed else 0)
PY

main() {
    [[ $EUID -eq 0 ]] || { echo "check-doctor: run it with sudo" >&2; exit 1; }
    [[ -f $UNIT ]] || { echo "check-doctor: the doctor is not installed" >&2; exit 1; }
    local owner home setting
    local -a options=()
    owner="$(sed -n 's/^SocketUser=//p' /etc/systemd/system/sisyphos-doctor.socket)"
    home="$(getent passwd "$owner" | cut -d: -f6)"
    while IFS= read -r setting; do options+=("--property=$setting"); done < <(sandbox_settings "$UNIT")
    systemd-run --quiet --wait --pipe --collect "${options[@]}" /usr/bin/python3 -I -c "$TRY_PY" "$home"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main "$@"; exit $?; fi
