#!/usr/bin/env bash
# Managed host observation and daily audit. Run from the verified bundle, never source the application environment.
set -euo pipefail
umask 077
root=/opt/repoguard
state="$root/.deploy-state"
collector="$root/scripts/host-observation.py"
unit=repoguard-host-observation
units=/etc/systemd/system
fail() { echo "host_install=$1" >&2; exit 1; }

[[ $EUID == 0 && $# == 1 && ( $1 == INSTALL-HOST-OBSERVATION || $1 == UPGRADE-HOST-OBSERVATION ||
    $1 == INSTALL-DAILY-AUDIT || $1 == DAILY-AUDIT-STATUS ) ]] || fail confirmation_required
for directory in /opt "$root" "$root/scripts" "$state"; do
    [[ -d "$directory" && "$(realpath -e "$directory")" == "$directory" &&
       "$(stat -c %u "$directory")" == 0 ]] || fail unsafe_directory
    (( (8#$(stat -c %a "$directory") & 0022) == 0 )) || fail writable_directory
done
[[ ! -L "$root/.deploy.lock" ]] || fail unsafe_lock
if [[ $1 == DAILY-AUDIT-STATUS ]]; then
    exec 9<"$root/.deploy.lock"
else
    exec 9>>"$root/.deploy.lock"
fi
flock -n 9 || fail deployment_in_progress

managed_file() {
    [[ -f "$1" && ! -L "$1" && "$(stat -c '%u:%h' "$1")" == 0:1 ]] || fail unsafe_managed_file
    (( (8#$(stat -c %a "$1") & 0022) == 0 )) || fail writable_managed_file
}

verify_timer() {
    systemctl is-enabled --quiet "$unit.timer"
    systemctl is-active --quiet "$unit.timer"
}

audit_rollback() {
    local code=$?
    trap - EXIT HUP INT TERM
    set +e
    systemctl disable --now "$audit.timer" 2>/dev/null
    systemctl stop "$audit.service" 2>/dev/null
    rm -f -- "$units/$audit.timer" "$units/$audit.service" "$audit_script"
    systemctl daemon-reload
    echo daily_audit=rolled_back >&2
    exit "$code"
}

audit_status() {
    managed_file "$audit_script"
    cmp -s scripts/host-daily-audit.py "$audit_script" || fail modified_audit
    for name in "$audit".{service,timer}; do
        managed_file "$units/$name"
        cmp -s "config/systemd/$name" "$units/$name" || fail modified_audit_unit
        [[ "$(systemctl show -p FragmentPath --value "$name")" == "$units/$name" &&
           -z "$(systemctl show -p DropInPaths --value "$name")" &&
           "$(systemctl show -p NeedDaemonReload --value "$name")" == no ]] || fail unexpected_audit_unit
    done
    systemctl is-enabled --quiet "$audit.timer"
    systemctl is-active --quiet "$audit.timer"
    systemctl show "$audit.timer" -p NextElapseUSecRealtime -p LastTriggerUSec
    managed_file "$state/host-daily-audit.json"
    python3 -I -B - "$state/host-daily-audit.json" <<'PY'
from datetime import datetime, timezone, timedelta
import json
from pathlib import Path
import sys

path = Path(sys.argv[1])
if path.stat().st_size > 1048576:
    sys.exit('daily_audit=oversize')
day = str(datetime.now(timezone(timedelta(hours=8))).date() - timedelta(days=1))
record = json.loads(path.read_bytes())[day]
summary = record['day']
if summary['date'] != day or record['result'] != 'OK' or summary['sampled'] != 288 or summary['missing'] != 0:
    sys.exit('daily_audit=review_required')
print(f'daily_audit_date={day} sampled=288 missing=0 result=OK')
PY
}

install_audit() {
    for file in "$audit_script" "$units/$audit".{service,timer} "$units/$audit".{service,timer}.d \
        "$units/timers.target.wants/$audit.timer"; do
        [[ ! -e "$file" && ! -L "$file" ]] || fail audit_already_present
    done
    for name in "$audit".{service,timer}; do
        [[ "$(systemctl show -p LoadState --value "$name")" == not-found &&
           -z "$(systemctl show -p DropInPaths --value "$name")" ]] || fail audit_override
    done
    for file in "$state"/host-daily-audit.{json,lock}; do
        if [[ -e "$file" || -L "$file" ]]; then managed_file "$file"; fi
    done
    systemd-analyze verify "config/systemd/$audit.service" "config/systemd/$audit.timer"
    trap audit_rollback EXIT
    trap 'exit 1' HUP INT TERM
    install -m 0644 scripts/host-daily-audit.py "$audit_script"
    for name in "$audit".{service,timer}; do
        install -m 0644 "config/systemd/$name" "$units/$name"
    done
    systemctl daemon-reload
    for name in "$audit".{service,timer}; do
        [[ "$(systemctl show -p FragmentPath --value "$name")" == "$units/$name" &&
           -z "$(systemctl show -p DropInPaths --value "$name")" ]] || fail unexpected_audit_unit
    done
    systemctl start "$audit.service"
    systemctl enable --now "$audit.timer"
    audit_status
    trap - EXIT HUP INT TERM
    echo daily_audit=verified
}

if [[ $1 == INSTALL-DAILY-AUDIT || $1 == DAILY-AUDIT-STATUS ]]; then
    audit=repoguard-host-daily-audit
    audit_script="$root/scripts/host-daily-audit.py"
    managed_file "$collector"
    cmp -s scripts/host-observation.py "$collector" || fail upgrade_collector_first
    verify_timer
    timeout 20s python3 -I -B "$collector" status >/dev/null
    if [[ $1 == INSTALL-DAILY-AUDIT ]]; then
        install_audit
    else
        audit_status
    fi
    exit 0
fi

upgrade_cleanup() {
    local code=$?
    trap - EXIT HUP INT TERM
    if [[ "$swapping" == yes ]]; then
        if ! mv -fT -- "$work/original" "$collector"; then
            echo host_upgrade=rollback_failed >&2
            exit 1
        fi
        echo host_upgrade=rolled_back >&2
    fi
    rm -f -- "$work/candidate" "$work/original"
    rmdir "$work"
    exit "$code"
}

upgrade_collector() {
    managed_file "$collector"
    managed_file "$state/host-observation.lock"
    managed_file "$state/host-observation.json"
    for name in "$unit".{service,timer}; do
        managed_file "$units/$name"
        cmp -s "config/systemd/$name" "$units/$name" || fail modified_unit
        [[ "$(systemctl show -p FragmentPath --value "$name")" == "$units/$name" &&
           -z "$(systemctl show -p DropInPaths --value "$name")" &&
           "$(systemctl show -p NeedDaemonReload --value "$name")" == no ]] || fail unexpected_unit
    done
    verify_timer
    if cmp -s scripts/host-observation.py "$collector"; then
        timeout 20s python3 -I -B "$collector" status >/dev/null
        echo host_upgrade=already_current
        return
    fi
    # First managed version (6f36e157) and rolling report version (4824cc87).
    case "$(sha256sum "$collector" | cut -d ' ' -f1)" in
        3f772e506171e7398c4e5c3de22797431c7c4990c3355c196157712b6951d28e|\
        512bd432cacf4e4865adbc1194e466a8692f7de2c5aee1a35c595a3aeb8329cb|\
        23aa067ab0a47956636beac5b70423e9db7a28e4967c5763f8adc78868c760ca|\
        06225afea095fac8899501fcccc43aa4ecd06212201bde6074e22eeab7008e5e) ;;
        *) fail unmanaged_collector ;;
    esac
    work=$(mktemp -d "$root/scripts/.host-upgrade.XXXXXXXX")
    swapping=no
    trap upgrade_cleanup EXIT
    trap 'exit 1' HUP INT TERM
    install -m 0644 scripts/host-observation.py "$work/candidate"
    # Read the existing state without running a sample or touching the timer.
    timeout 20s python3 -I -B "$work/candidate" status >/dev/null
    cp -p -- "$collector" "$work/original"
    swapping=yes
    mv -fT -- "$work/candidate" "$collector"
    local first
    first=$(timeout 20s python3 -I -B "$collector" status | python3 -I -B -c '
import json, sys, time
print(max(json.load(sys.stdin)["latest"]["slot"], int(time.time()) // 300))
')
    for _ in {1..72}; do
        sleep 5
        verify_timer
        local latest
        latest=$(timeout 20s python3 -I -B "$collector" status | python3 -I -B -c '
import json, sys
latest = json.load(sys.stdin)["latest"]
if not all(latest[k] is True for k in ("backend", "backend-worker", "mysql", "rabbitmq", "edge")):
    sys.exit("host_upgrade=unhealthy_sample")
print(latest["slot"])
')
        if (( latest > first )); then
            cmp -s scripts/host-observation.py "$collector" || fail changed_collector
            swapping=no
            echo host_upgrade=verified
            return
        fi
    done
    fail timer_sample_timeout
}

if [[ $1 == UPGRADE-HOST-OBSERVATION ]]; then
    upgrade_collector
    exit 0
fi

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
