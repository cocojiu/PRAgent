#!/usr/bin/env bash
# Exercise the actual image entrypoint against disposable services on a GitHub-hosted runner.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${PROBE_RUNNER:-} == github-hosted ]] || exit 2
[[ ${1:-} =~ ^sha256:[0-9a-f]{64}$ && ${2:-} =~ ^[0-9a-f]{40}$ ]] || exit 2
export SMOKE_BACKEND_IMAGE="ghcr.io/cocojiu/pragent-backend@$1"
image_id=$(docker image inspect --format '{{.Id}}' "$SMOKE_BACKEND_IMAGE")
[[ $(docker image inspect --format '{{ index .Config.Labels "org.opencontainers.image.revision" }}' "$image_id") == "$2" ]]

for key in SMOKE_MYSQL_ROOT_PASSWORD SMOKE_MYSQL_PASSWORD SMOKE_RABBITMQ_PASSWORD \
    REPOGUARD_SECURITY_ENCRYPTION_KEY REPOGUARD_SECURITY_ENCRYPTION_SALT \
    SMOKE_AUTH_TOKEN_SECRET SMOKE_ADMIN_API_KEY REPOGUARD_GITHUB_WEBHOOK_SECRET; do
    value="CI!1-$(openssl rand -hex 32)"
    echo "::add-mask::$value"
    export "$key=$value"
done
export REPOGUARD_SECURITY_ENCRYPTION_KEY_ID=ci-worker-001
export SMOKE_BACKEND_PORT=18081 SMOKE_BACKEND_MEM_LIMIT=768m SMOKE_RABBITMQ_MEM_LIMIT=512m SMOKE_MYSQL_MEM_LIMIT=768m
project="worker-probe-$(openssl rand -hex 8)"
PROBE_CONTROL=$(mktemp -d)
export PROBE_CONTROL PROBE_BASE="$PWD/docker-compose.smoke.yml"
compose=(docker compose --env-file /dev/null -p "$project" -f docker-compose.smoke.yml -f .github/checks/worker-startup.compose.yml)
cleanup() {
    local status=$?
    if (( status != 0 )); then
        "${compose[@]}" ps -a || true
        "${compose[@]}" logs --tail 150 backend worker | grep -E 'Exception|Caused by:|Runtime role initialized|ERROR' || true
    fi
    "${compose[@]}" down -v --timeout 15 || status=1
    rm -f "$PROBE_CONTROL/permit"
    rmdir "$PROBE_CONTROL"
    exit "$status"
}
trap cleanup EXIT
chmod 755 "$PROBE_CONTROL"
touch "$PROBE_CONTROL/permit"
chmod 444 "$PROBE_CONTROL/permit"
"${compose[@]}" config --format json | jq -e '
    .networks.default.internal == true and
    (.services | keys == ["backend","mysql","rabbitmq","worker"]) and
    all(.services[]; (.ports // [] | length) == 0 and (.networks | keys) == ["default"]) and
    .services.worker.read_only == true and
    .services.worker.environment.SPRING_FLYWAY_ENABLED == "false" and
    .services.worker.image == .services.backend.image' >/dev/null

check_health() {
    local id
    id=$("${compose[@]}" ps -q "$1")
    [[ $(docker inspect -f '{{.Image}} {{.State.Health.Status}}' "$id") == "$image_id healthy" ]]
    "${compose[@]}" logs "$1" | grep -F "Runtime role initialized role=$2 deploymentMode=split"
}

check_consumers() {
    local expected=$1 queues
    for attempt in {1..12}; do
        queues=$("${compose[@]}" exec -T rabbitmq rabbitmqctl -q list_queues -p /repoguard name consumers)
        if awk -v count="$expected" '
            $1 == "repoguard.review.queue.v3" { review = ($2 == count) }
            $1 == "repoguard.notification.queue" { notification = ($2 == count) }
            END { exit !(review && notification) }' <<<"$queues"; then
            echo "review_consumers=$expected notification_consumers=$expected"
            return 0
        fi
        sleep 2
    done
    echo "Expected $expected consumers per queue" >&2
    return 1
}

"${compose[@]}" up -d --wait --wait-timeout 240 backend
check_health backend api
"${compose[@]}" up -d --wait --wait-timeout 180 worker
check_health worker worker
check_consumers 1
"${compose[@]}" exec -T worker sh -ec 'test -r /control/permit'
rm -f "$PROBE_CONTROL/permit"
"${compose[@]}" exec -T worker sh -ec 'test ! -e /control/permit'
check_health worker worker
"${compose[@]}" stop -t 30 worker
check_consumers 0
check_health backend api
echo "Worker startup, permit visibility and consumer shutdown verified"
