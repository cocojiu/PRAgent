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
sudo -n cmp scripts/host-observation.py "$root/scripts/host-observation.py"
first=$("${status[@]}" < scripts/host-observation.py | jq -er .latest.slot)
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
