#!/usr/bin/env bash
# Input is a digest-verified, encrypted mysqldump containing CREATE DATABASE and USE.
set -Eeuo pipefail
umask 077
[[ $# == 1 && -s "$1" && ${#BACKUP_ENCRYPTION_PASSWORD} -ge 32 ]] || exit 2
image="mysql:8.0.46@sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b"
export MYSQL_ROOT_PASSWORD="$(openssl rand -hex 32)"
[[ ${#MYSQL_ROOT_PASSWORD} == 64 ]]
container="$(docker create --network none --memory 1g --cpus 1 --log-driver none \
    --env MYSQL_ROOT_PASSWORD "$image" --skip-log-bin --local-infile=0 --secure-file-priv=NULL)"
[[ "$container" =~ ^[0-9a-f]{64}$ ]]
work=""
cleanup() {
    docker rm -fv "$container" >/dev/null
    if [[ -n "$work" ]]; then rm -f -- "$work/manifest" "$work/reference"; rmdir -- "$work"; fi
}
trap cleanup EXIT
work="$(mktemp -d)"
unset MYSQL_ROOT_PASSWORD
docker start "$container" >/dev/null
query() {
    docker exec -i "$container" sh -ec \
      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=TCP --host=127.0.0.1 --user=root --batch --skip-column-names --binary-mode --local-infile=0'
}
for attempt in {1..90}; do
    if query <<<"SELECT 1" >/dev/null 2>&1; then break; fi
    sleep 1
done
openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -md sha256 \
    -pass env:BACKUP_ENCRYPTION_PASSWORD -in "$1" | gzip -dc | query >/dev/null 2>&1
tables="$(query <<<"SELECT COUNT(*) FROM information_schema.tables WHERE table_type='BASE TABLE'
    AND table_schema NOT IN ('mysql','information_schema','performance_schema','sys')")"
[[ "$tables" =~ ^[1-9][0-9]*$ ]]
# The pinned image provides the mysql client, but may omit mysqlcheck.
query <<'SQL' | query 2>/dev/null | awk -F '\t' -v expected="$tables" '
    $3 == "status" && $4 == "OK" { passed++; next }
    { bad = 1 }
    END { if (bad || passed != expected) exit 1 }'
SELECT CONCAT('CHECK TABLE `', REPLACE(table_schema, '`', '``'), '`.`', REPLACE(table_name, '`', '``'), '`;')
FROM information_schema.tables WHERE table_type='BASE TABLE'
AND table_schema NOT IN ('mysql','information_schema','performance_schema','sys')
AND table_schema REGEXP '^[A-Za-z0-9_]+$' AND table_name REGEXP '^[A-Za-z0-9_]+$';
SQL

# Compare all business rows to the exact downloaded snapshot, independent of row order.
database="$(query <<<"SELECT DISTINCT table_schema FROM information_schema.tables WHERE table_type='BASE TABLE'
    AND table_schema NOT IN ('mysql','information_schema','performance_schema','sys')")"
[[ "$database" =~ ^[A-Za-z0-9_]+$ ]]
query <<<"SELECT table_name,0 FROM information_schema.tables WHERE table_type='BASE TABLE'
    AND table_schema='$database'" >"$work/manifest"
digest=(python3 -I -B "$(dirname -- "$0")/backup-data-digest.py" --manifest "$work/manifest" --temporary-directory "$work")
expected="$(openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -md sha256 \
    -pass env:BACKUP_ENCRYPTION_PASSWORD -in "$1" | gzip -dc | "${digest[@]}" --save-tables "$work/reference")"
actual="$(docker exec "$container" sh -ec '
    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump --user=root --single-transaction --quick \
        --skip-lock-tables --routines --triggers --events --hex-blob --order-by-primary \
        --skip-extended-insert --complete-insert --add-locks --skip-no-autocommit --tz-utc \
        --skip-comments --default-character-set=utf8mb4 --set-gtid-purged=OFF --column-statistics=0 \
        --no-tablespaces --databases "$1"' sh "$database" \
    | "${digest[@]}" --compare-tables "$work/reference")"
IFS=$'\t' read -r algorithm _ hash rows count <<<"$expected"
IFS=$'\t' read -r restored _ actual_hash actual_rows actual_count changed <<<"$actual"
[[ "$algorithm" == "$restored" && "$rows" == "$actual_rows" && "$count" == "$tables" && "$actual_count" == "$tables" ]]
[[ ( "$changed" == none && "$hash" == "$actual_hash" ) || "$changed" == legacy_cost_equal ]]
echo "OFFSITE_ROWS_VERIFIED=true"
