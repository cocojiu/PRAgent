# Executed by the protected workflow with a private staging directory.
set -euo pipefail
work=/root/repoguard-pr345-a9ef6f99
cd "$work"
exec 9>job.lock
flock -n 9
test ! -e result39773-cap011.log
grep -Fxq 'POLICY_AND_DIGEST_MATCH' result39773.log
grep -Fxq 'prior_calls=0 evaluation_reservation_tokens=39773 estimated_cost_upper_bound=0.1041820000' result39773.log
grep -Fxq 'JOB_FAILED IllegalStateException' result39773.log
if grep -q '^{"' result39773.log; then exit 1; fi
grep -q '^{"stage":"generation","ledger":"SETTLED","request_sha256":"a9ef6f996e592eb334e0ee45a5f8cf56c0459137b7ea849ac925da427446216e",' result36701.log
grep -Fxq 'JOB_FAILED BudgetExceededException' result.log
echo 'a9ef6f996e592eb334e0ee45a5f8cf56c0459137b7ea849ac925da427446216e  generation-body.json' | sha256sum -c --status
tar -xzf "$stage/classes.tgz" -C "$stage"
chmod -R a+rX "$stage/com"
worker=repoguard-backend-worker
image=$(docker inspect -f '{{.Image}}' "$worker")
test "$(awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo)" -ge 512
mounts=()
for name in spring.datasource.password repoguard.security.encryption-key repoguard.security.encryption-salt; do
  dest="/run/secrets/$name"
  source=$(docker inspect -f '{{range .Mounts}}{{println .Destination .Source}}{{end}}' "$worker" |
    awk -v dest="$dest" -v name="$name" '$1==dest {print $2} $1=="/run/secrets" {print $2 "/" name}')
  test -f "$source"
  mounts+=(--mount "type=bind,source=$source,target=$dest,readonly")
done
for name in SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME REPOGUARD_SECURITY_ENCRYPTION_KEY_ID; do
  value=$(docker exec "$worker" printenv "$name")
  test -n "$value"
  export "$name=$value"
done
docker run --rm --name repoguard-pr345-once --memory 256m --memory-swap 256m --cpus 0.75 \
  --read-only --tmpfs /tmp:rw,size=16m --cap-drop ALL --security-opt no-new-privileges \
  --network "container:$worker" "${mounts[@]}" \
  -v "$stage/com:/job/com:ro" -v "$work/generation-body.json:/job/body.json:ro" \
  -e SPRING_DATASOURCE_URL -e SPRING_DATASOURCE_USERNAME -e REPOGUARD_SECURITY_ENCRYPTION_KEY_ID \
  --entrypoint java "$image" -Xmx80m -XX:MaxMetaspaceSize=96m -XX:ActiveProcessorCount=1 \
  -cp '/job:/app/BOOT-INF/classes:/app/BOOT-INF/lib/*' com.repoguard.agent.review.Pr345Job send /job/body.json \
  > result39773-cap011.log 2>&1 || { echo 'Generation stopped. Inspect the protected host receipt before any retry.' >&2; exit 1; }
# Only the fixed-schema receipt can leave the production host.
grep '^{"stage":"generation",' result39773-cap011.log
