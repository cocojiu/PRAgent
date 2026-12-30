#!/usr/bin/env bash
# First install only. Run from the verified bundle, never source the application environment.
set -euo pipefail
umask 077
root=/opt/repoguard
state="$root/.deploy-state"
collector="$root/scripts/host-observation.py"
unit=repoguard-host-observation
units=/etc/systemd/system
fail() { echo "host_install=$1" >&2; exit 1; }

[[ $EUID == 0 && $# == 1 && $1 == INSTALL-HOST-OBSERVATION ]] || fail confirmation_required
for directory in /opt "$root" "$root/scripts" "$state"; do
    [[ -d "$directory" && "$(realpath -e "$directory")" == "$directory" &&
       "$(stat -c %u "$directory")" == 0 ]] || fail unsafe_directory
    (( (8#$(stat -c %a "$directory") & 0022) == 0 )) || fail writable_directory
done
[[ ! -L "$root/.deploy.lock" ]] || fail unsafe_lock
exec 9>>"$root/.deploy.lock"
flock -n 9 || fail deployment_in_progress
for file in "$collector" "$state"/host-observation{.lock,.json,-yesterday.json}; do
    [[ ! -e "$file" && ! -L "$file" ]] || fail already_present
done
for name in "$unit".{service,timer}; do
    [[ ! -e "$units/$name" && ! -L "$units/$name" &&
       "$(systemctl show -p LoadState --value "$name")" == not-found ]] || fail unit_exists
    [[ ! -e "$units/$name.d" && ! -L "$units/$name.d" ]] || fail unit_override
done
[[ ! -e "$units/timers.target.wants/$unit.timer" &&
   ! -L "$units/timers.target.wants/$unit.timer" ]] || fail timer_link_exists
systemd-analyze verify "config/systemd/$unit.service" "config/systemd/$unit.timer"

rollback() {
    local code=$?
    trap - EXIT
    set +e
    systemctl disable --now "$unit.timer" 2>/dev/null
    systemctl stop "$unit.service" 2>/dev/null
    rm -f -- "$units/$unit.timer" "$units/$unit.service" "$collector" \
        "$state"/host-observation{.lock,.json,-yesterday.json}
    systemctl daemon-reload
    echo host_install=failed >&2
    exit "$code"
}
trap rollback EXIT
trap 'exit 1' HUP INT TERM
install -m 0644 scripts/host-observation.py "$collector"
for name in "$unit".{service,timer}; do
    install -m 0644 "config/systemd/$name" "$units/$name"
done
systemctl daemon-reload
for name in "$unit".{service,timer}; do
    [[ "$(systemctl show -p FragmentPath --value "$name")" == "$units/$name" &&
       -z "$(systemctl show -p DropInPaths --value "$name")" ]] || fail unexpected_unit
done
systemctl start "$unit.service"
python3 -I -B "$collector" status | python3 -I -B -c '
import json, sys
data = json.load(sys.stdin)
if data["stale"] or not all(data["latest"][key] is True for key in ("backend", "backend-worker", "mysql", "rabbitmq", "edge")):
    sys.exit("host_install=unhealthy_first_sample")
'
systemctl enable --now "$unit.timer"
systemctl is-enabled --quiet "$unit.timer"
systemctl is-active --quiet "$unit.timer"
trap - EXIT HUP INT TERM
echo host_install=verified
