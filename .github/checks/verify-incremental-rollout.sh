#!/usr/bin/env bash
# Usage: bash .github/checks/verify-incremental-rollout.sh sha256:<backend digest> <git SHA>
set -euo pipefail
umask 022
[[ ${1:-} =~ ^sha256:[0-9a-f]{64}$ && ${2:-} =~ ^[0-9a-f]{40}$ ]] || exit 2
image="ghcr.io/cocojiu/pragent-backend@$1"
docker pull "$image"
[[ $(docker image inspect --format '{{ index .Config.Labels "org.opencontainers.image.revision" }}' "$image") == "$2" ]]
[[ $(docker image inspect --format '{{ .Config.User }}' "$image") == 10001:10001 ]]
work=$(mktemp -d)
container=''
cleanup() {
    if [[ -n $container ]]; then docker rm -f "$container" >/dev/null || true; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
mkdir "$work/classes" "$work/control"
container=$(docker create --network none "$image")
docker cp "$container:/app/BOOT-INF" "$work/boot"
docker rm "$container" >/dev/null
container=''
javac --release 25 -proc:none -cp "$work/boot/classes:$work/boot/lib/*" -d "$work/classes" \
    "$(dirname "$0")/IncrementalRolloutProbe.java"
chmod -R a+rX "$work/classes" "$work/control"
for percent in 0 10 25 50 100; do
    touch "$work/control/permit"
    chmod 0444 "$work/control/permit"
    container=$(docker run -d --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
        --tmpfs /tmp:rw,noexec,nosuid,size=32m --memory 384m --pids-limit 128 \
        --mount "type=bind,src=$work/classes,dst=/probe,readonly" \
        --mount "type=bind,src=$work/control,dst=/control,readonly" \
        --entrypoint java "$image" -cp '/probe:/app/BOOT-INF/classes:/app/BOOT-INF/lib/*' \
        -Drepoguard.review.pipeline.incremental-enabled=true \
        "-Drepoguard.review.pipeline.incremental-rollout=7/acme/demo=$percent" \
        -Drepoguard.review.pipeline.incremental-permit-file=/control/permit \
        com.repoguard.agent.review.IncrementalRolloutProbe "$percent" container)
    for attempt in {1..60}; do
        if docker logs "$container" | grep -Fxq "SELECTED=$percent"; then break; fi
        [[ $(docker inspect -f '{{.State.Running}}' "$container") == true ]] || break
        sleep 0.25
    done
    docker logs "$container" | grep -Fx "SELECTED=$percent"
    rm -f -- "$work/control/permit"
    [[ $(timeout 40 docker wait "$container") == 0 ]]
    docker logs "$container" | grep -Fx 'AFTER_REVOCATION=0'
    docker rm "$container" >/dev/null
    container=''
done
