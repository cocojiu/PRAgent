#!/usr/bin/env bash
# Only on a fresh GitHub-hosted VM, with disposable loopback-only fixtures.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${PROBE_RUNNER:-} == github-hosted && $EUID != 0 ]]
root=/opt/repoguard
unit=repoguard-host-observation
state="$root/.deploy-state"
image=caddy:2.11.4-alpine@sha256:5f5c8640aae01df9654968d946d8f1a56c497f1dd5c5cda4cf95ab7c14d58648
# Hosted Ubuntu exposes /opt as 0777. Harden this disposable VM before creating
# root-owned fixtures. The production installer must never change /opt permissions.
[[ ! -L /opt && $(stat -c %u /opt) == 0 ]]
sudo -n chmod go-w /opt
sudo -n mkdir -m 0755 "$root"
sudo -n install -d -m 0700 "$state" "$root/scripts"
sudo -n test ! -e "/etc/systemd/system/$unit.service"
sudo -n test ! -e "/etc/systemd/system/$unit.timer"
systemd-analyze calendar '*-*-* 00,06,12,18:17:00 Asia/Shanghai'
sudo -n systemd-analyze verify config/systemd/repoguard-host-daily-audit.{service,timer}
systemd-analyze calendar '*-*-* *:02/5:00'
sudo -n systemd-analyze verify config/systemd/repoguard-release-observer.{service,timer}
installer=(sudo -n bash scripts/install-host-observation.sh)
status=(sudo -n python3 -I -B - status)
sudo -n stat -c '%n owner=%u mode=%a' /opt "$root" "$state" "$root/scripts"
sudo -n chmod 0775 "$root"
if "${installer[@]}" INSTALL-HOST-OBSERVATION > "$RUNNER_TEMP/unsafe.log" 2>&1; then exit 1; fi
grep -Fx 'host_install=writable_directory' "$RUNNER_TEMP/unsafe.log"
sudo -n chmod 0755 "$root"
if "${status[@]}" < scripts/host-observation.py > "$RUNNER_TEMP/missing.log"; then exit 1; fi
grep -Fx 'host_observation=NO_DATA' "$RUNNER_TEMP/missing.log"
sudo -n test ! -e "$state/host-observation.lock"
if "${installer[@]}" INVALID; then exit 1; fi
if "${installer[@]}" INSTALL-HOST-OBSERVATION > "$RUNNER_TEMP/first.log" 2>&1; then exit 1; fi
cat "$RUNNER_TEMP/first.log"
grep -Fx 'host_install=unhealthy_first_sample' "$RUNNER_TEMP/first.log"
for file in "/etc/systemd/system/$unit".{service,timer} "$root/scripts/host-observation.py" \
    "$state"/host-observation{.json,.lock,-yesterday.json}; do
    sudo -n test ! -e "$file"
done
docker pull "$image"
for name in backend backend-worker mysql rabbitmq; do
    docker run -d --network none --name "repoguard-$name" --health-cmd=true --health-interval=1s \
        --entrypoint sleep "$image" 900
done
printf '%s\n' '{' '  admin off' '}' ':80 {' '  bind 127.0.0.1' '  respond /healthz "ok"' '}' > "$RUNNER_TEMP/Caddyfile"
docker run -d --network host --name observation-edge -v "$RUNNER_TEMP/Caddyfile:/etc/caddy/Caddyfile:ro" \
    "$image" caddy run --config /etc/caddy/Caddyfile --adapter caddyfile
curl --retry 12 --retry-connrefused --retry-delay 1 --fail http://127.0.0.1/healthz
for name in backend backend-worker mysql rabbitmq; do
    for i in {1..20}; do
        [[ $(docker inspect -f '{{.State.Health.Status}}' "repoguard-$name") == healthy ]] && break
        sleep 1
    done
    [[ $(docker inspect -f '{{.State.Health.Status}}' "repoguard-$name") == healthy ]]
done
"${installer[@]}" INSTALL-HOST-OBSERVATION
if "${installer[@]}" INSTALL-HOST-OBSERVATION; then exit 1; fi
systemctl is-active --quiet "$unit.timer"
collector="$root/scripts/host-observation.py"
legacy=previous-host/scripts/host-observation.py
upgrade=UPGRADE-HOST-OBSERVATION
sudo -n cmp scripts/host-observation.py "$collector"
first=$("${status[@]}" < scripts/host-observation.py | jq -er .latest.slot)
# Refuse a modified collector, a changed unit and incorrect confirmation.
cp scripts/host-observation.py "$RUNNER_TEMP/modified.py"
echo '# unmanaged' >> "$RUNNER_TEMP/modified.py"
sudo -n install -m 0644 "$RUNNER_TEMP/modified.py" "$collector"
if "${installer[@]}" "$upgrade" > "$RUNNER_TEMP/unmanaged.log" 2>&1; then exit 1; fi
grep -qx host_install=unmanaged_collector "$RUNNER_TEMP/unmanaged.log"
sudo -n install -m 0644 "$legacy" "$collector"
if "${installer[@]}" WRONG; then exit 1; fi
fixture=$(mktemp -d)
mkdir -p "$fixture/scripts" "$fixture/config/systemd"
cp scripts/{install-host-observation.sh,host-observation.py} "$fixture/scripts/"
cp config/systemd/"$unit".{service,timer} "$fixture/config/systemd/"
echo '# changed' >> "$fixture/config/systemd/$unit.service"
if (cd "$fixture" && "${installer[@]}" "$upgrade") > "$RUNNER_TEMP/unit.log" 2>&1; then exit 1; fi
grep -qx host_install=modified_unit "$RUNNER_TEMP/unit.log"
cp "config/systemd/$unit.service" "$fixture/config/systemd/"
# A candidate that passes the staging check but fails after the atomic rename.
cat > "$fixture/scripts/host-observation.py" <<'PY'
import sys
if __file__ == "/opt/repoguard/scripts/host-observation.py" and sys.argv[1] == "status":
    sys.exit(42)
PY
cat scripts/host-observation.py >> "$fixture/scripts/host-observation.py"
if (cd "$fixture" && "${installer[@]}" "$upgrade") > "$RUNNER_TEMP/rollback.log" 2>&1; then exit 1; fi
grep -qx host_upgrade=rolled_back "$RUNNER_TEMP/rollback.log"
sudo -n cmp "$legacy" "$collector"
systemctl is-active --quiet "$unit.timer"
"${installer[@]}" "$upgrade" | grep -x host_upgrade=verified
sudo -n cmp scripts/host-observation.py "$collector"
"${installer[@]}" "$upgrade" | grep -x host_upgrade=already_current
sudo -n jq -e --argjson first "$first" 'any(.rows[]; .slot == $first)' "$state/host-observation.json"
audit=repoguard-host-daily-audit
if "${installer[@]}" INSTALL-DAILY-AUDIT > "$RUNNER_TEMP/incomplete.log" 2>&1; then exit 1; fi
grep -qx daily_audit=rolled_back "$RUNNER_TEMP/incomplete.log"
sudo -n test ! -e "$root/scripts/host-daily-audit.py"
sudo -n test ! -e "/etc/systemd/system/$audit.timer"
sudo -n test ! -e "/etc/systemd/system/$audit.service"
systemctl is-active --quiet "$unit.timer"
# Populate only the previous Beijing day in the disposable runner.
sudo -n python3 -I -B - "$state" <<'PY'
from datetime import datetime, timedelta, timezone
import fcntl
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
with (root / 'host-observation.lock').open('r+') as lock:
    fcntl.flock(lock, fcntl.LOCK_EX)
    path = root / 'host-observation.json'
    data = json.loads(path.read_bytes())
    start = int(datetime.now(timezone(timedelta(hours=8))).replace(
        hour=0, minute=0, second=0, microsecond=0).timestamp()) // 300
    current = [r for r in data['rows'] if r['slot'] >= start]
    data['rows'] = [dict(data['rows'][-1], slot=i) for i in range(start - 288, start)] + current
    path.write_text(json.dumps(data))
PY
"${installer[@]}" INSTALL-DAILY-AUDIT | grep -x daily_audit=verified
"${installer[@]}" DAILY-AUDIT-STATUS | grep -F 'sampled=288 missing=0 result=OK'
if "${installer[@]}" INSTALL-DAILY-AUDIT > "$RUNNER_TEMP/duplicate.log" 2>&1; then exit 1; fi
grep -qx host_install=audit_already_present "$RUNNER_TEMP/duplicate.log"
systemctl is-active --quiet "$audit.timer"
sudo -n systemctl disable --now "$audit.timer"
for i in {1..70}; do
    sleep 5
    "${status[@]}" < scripts/host-observation.py > "$RUNNER_TEMP/report.json"
    if jq -e --argjson first "$first" '.latest.slot > $first and .stale == false and
        (.latest | .backend and .["backend-worker"] and .mysql and .rabbitmq and .edge)' "$RUNNER_TEMP/report.json"; then
        systemctl show "$unit.timer" -p LastTriggerUSec
        sudo -n systemctl disable --now "$unit.timer"
        echo 'Verified a new healthy sample from the five-minute timer'
        exit 0
    fi
done
exit 1
