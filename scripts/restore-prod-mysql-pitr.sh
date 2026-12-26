#!/usr/bin/env bash

set -Eeuo pipefail

TARGET_CONTAINER="${TARGET_CONTAINER:-}"
FULL_BACKUP_PATH="${FULL_BACKUP_PATH:-}"
BINLOG_ARCHIVE_DIRECTORY="${BINLOG_ARCHIVE_DIRECTORY:-}"
STOP_DATETIME_UTC="${STOP_DATETIME_UTC:-}"

fail() { echo "ERROR=$1" >&2; exit 1; }

[[ "${1:-}" == "--password-stdin" ]] || fail "password_must_be_supplied_via_stdin"
IFS= read -r BACKUP_ENCRYPTION_PASSWORD
export BACKUP_ENCRYPTION_PASSWORD
[[ ${#BACKUP_ENCRYPTION_PASSWORD} -ge 32 ]] || fail "backup_encryption_password_too_short"
[[ "${TARGET_CONTAINER}" =~ ^repoguard-mysql-pitr-[A-Za-z0-9_.-]+$ ]] || fail "unsafe_target_container"
[[ -f "${FULL_BACKUP_PATH}" ]] || fail "full_backup_not_found"
[[ -d "${BINLOG_ARCHIVE_DIRECTORY}" ]] || fail "binlog_archive_directory_not_found"
[[ "${STOP_DATETIME_UTC}" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}$ ]] \
  || fail "stop_datetime_must_be_utc_mysql_format"
for command_name in docker find grep gzip mktemp mysqlbinlog openssl python3; do
  command -v "${command_name}" >/dev/null 2>&1 || fail "missing_required_command_${command_name}"
done

temporary_dir="$(mktemp -d /tmp/repoguard-mysql-pitr.XXXXXX)"
cleanup() {
  local exit_code=$?
  set +e
  case "${temporary_dir}" in /tmp/repoguard-mysql-pitr.*) rm -rf -- "${temporary_dir}" ;; esac
  unset BACKUP_ENCRYPTION_PASSWORD
  return "${exit_code}"
}
trap cleanup EXIT

dump_path="${temporary_dir}/base.sql"
openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -md sha256 \
  -pass env:BACKUP_ENCRYPTION_PASSWORD -in "${FULL_BACKUP_PATH}" | gzip -dc >"${dump_path}"

source_line="$(LC_ALL=C grep -a -m2 -E '^-- CHANGE (REPLICATION SOURCE|MASTER) TO ' "${dump_path}")" \
  || fail "base_backup_has_no_binlog_coordinates"
# MySQL 8.0.46 still emits MASTER coordinates with --source-data=2.
source_pattern="^-- CHANGE REPLICATION SOURCE TO SOURCE_LOG_FILE='(mysql-bin\\.[0-9]{6})', SOURCE_LOG_POS=([0-9]+);$"
master_pattern="^-- CHANGE MASTER TO MASTER_LOG_FILE='(mysql-bin\\.[0-9]{6})', MASTER_LOG_POS=([0-9]+);$"
[[ "${source_line}" =~ ${source_pattern} || "${source_line}" =~ ${master_pattern} ]] \
  || fail "invalid_base_backup_binlog_coordinates"
start_file="${BASH_REMATCH[1]}"
start_position="${BASH_REMATCH[2]}"

preflight="$(dirname -- "${BASH_SOURCE[0]}")/mysql-pitr-preflight.py"
find "${BINLOG_ARCHIVE_DIRECTORY}" -maxdepth 1 -type f -name 'repoguard-binlog-*.tar.gz.enc' -print0 >"${temporary_dir}/archives"
while IFS= read -r -d '' archive; do
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -md sha256 \
    -pass env:BACKUP_ENCRYPTION_PASSWORD -in "${archive}" \
    | python3 -I -B "${preflight}" unpack "${temporary_dir}"
done <"${temporary_dir}/archives"
unset BACKUP_ENCRYPTION_PASSWORD

python3 -I -B "${preflight}" plan "${temporary_dir}" "${start_file}" "${start_position}" "${STOP_DATETIME_UTC}" \
  >"${temporary_dir}/plan"
binlogs=()
while IFS= read -r name; do
  binlogs+=("${temporary_dir}/${name}")
done <"${temporary_dir}/plan"
(( ${#binlogs[@]} > 0 )) || fail "no_binlogs_extracted"

# Decode the whole selected chain before changing the isolated target. Keep a single replay session.
TZ=UTC mysqlbinlog --no-defaults --verify-binlog-checksum --start-position="${start_position}" \
  --stop-datetime="${STOP_DATETIME_UTC}" "${binlogs[@]}" >"${temporary_dir}/replay.sql" \
  || fail "binlog_decode_failed"
[[ -s "${temporary_dir}/replay.sql" ]] || fail "empty_binlog_replay"

for input in "${dump_path}" "${temporary_dir}/replay.sql"; do
  docker exec -i "${TARGET_CONTAINER}" sh -lc \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --user=root --binary-mode=1' <"${input}"
done

echo "PITR_RESTORED=true"
echo "PITR_START_FILE=${start_file}"
echo "PITR_START_POSITION=${start_position}"
echo "PITR_STOP_DATETIME_UTC=${STOP_DATETIME_UTC}"
