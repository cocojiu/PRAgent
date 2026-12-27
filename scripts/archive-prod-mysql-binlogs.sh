#!/usr/bin/env bash

set -Eeuo pipefail

MYSQL_CONTAINER="${MYSQL_CONTAINER:-repoguard-mysql}"
BINLOG_ROOT="${BINLOG_ROOT:-/opt/repoguard/backups/mysql-binlog}"

fail() {
  echo "ERROR=$1" >&2
  exit 1
}

validate_binlog_name() {
  [[ "$1" =~ ^mysql-bin\.[0-9]{6}$ ]] || fail "invalid_binlog_name"
}

case "${BINLOG_ROOT}" in
  /opt/repoguard/backups/mysql-binlog | /opt/repoguard/backups/mysql-binlog/*) ;;
  *) fail "binlog_root_outside_allowed_path" ;;
esac

umask 077
install -m 700 -d "${BINLOG_ROOT}"

exec 9>"${BINLOG_ROOT}/.archive.lock"
flock -n 9 || fail "binlog_archive_already_running"

last_offsite=""
if [[ -f "${BINLOG_ROOT}/.last-offsite-binlog" ]]; then
  IFS= read -r last_offsite <"${BINLOG_ROOT}/.last-offsite-binlog"
  validate_binlog_name "${last_offsite}"
fi
pending="${BINLOG_ROOT}/.pending-archive"
# Locate the original ciphertext even for a pending receipt written by the previous release.
pending_path() {
  local file
  for file in "$BINLOG_ROOT/repoguard-binlog-${first#*.}-${end#*.}-"*.tar.gz.enc; do
    [[ -f "$file" && ! -L "$file" && -f "$file.sha256" && ! -L "$file.sha256" ]] || continue
    [[ "${file##*/}" =~ ^repoguard-binlog-[0-9]{6}-[0-9]{6}-[0-9]{8}T[0-9]{6}Z\.tar\.gz\.enc$ ]] || continue
    [[ "$(<"$file.sha256")" == "$digest  ${file##*/}" ]] || continue
    [[ "$(sha256sum -- "$file" | cut -d ' ' -f 1)" == "$digest" ]] || continue
    printf '%s\n' "$file"
    return 0
  done
  return 1
}

if [[ "${1:-}" == "--ack" ]]; then
  acknowledged="${2:-}"
  validate_binlog_name "${acknowledged}"
  [[ $# == 3 && "$3" =~ ^[0-9a-f]{64}$ && -f "$pending" ]] || fail "missing_archive_receipt"
  IFS=' ' read -r previous first end digest <"$pending" || fail "invalid_archive_receipt"
  validate_binlog_name "$first"
  [[ "$previous" == "${last_offsite:-initial}" && "$end" == "$acknowledged" && "$digest" == "$3" ]] \
    || fail "stale_archive_receipt"
  [[ "$first" < "$end" || "$first" == "$end" ]] || fail "invalid_archive_range"
  if [[ -n "$last_offsite" ]]; then
    (( 10#${first#*.} == 10#${last_offsite#*.} + 1 )) || fail "binlog_sequence_gap"
  fi
  verified_path="$(pending_path)" || fail "pending_archive_mismatch"
  printf '%s\n' "$digest" >"$verified_path.ack.tmp"
  mv -- "$verified_path.ack.tmp" "$verified_path.ack"
  printf '%s\n' "$acknowledged" >"${BINLOG_ROOT}/.last-offsite-binlog.tmp"
  mv -- "${BINLOG_ROOT}/.last-offsite-binlog.tmp" "${BINLOG_ROOT}/.last-offsite-binlog"
  echo "BINLOG_ACKNOWLEDGED=${acknowledged}"
  exit 0
fi

[[ "${1:-}" == "--password-stdin" ]] || fail "password_must_be_supplied_via_stdin"
IFS= read -r BACKUP_ENCRYPTION_PASSWORD
export BACKUP_ENCRYPTION_PASSWORD
[[ ${#BACKUP_ENCRYPTION_PASSWORD} -ge 32 ]] || fail "backup_encryption_password_too_short"

for command_name in awk cut date docker flock mktemp openssl sha256sum tar; do
  command -v "${command_name}" >/dev/null 2>&1 || fail "missing_required_command_${command_name}"
done

if [[ -f "$pending" ]]; then
  IFS=' ' read -r previous first end digest <"$pending" || fail "invalid_archive_receipt"
  validate_binlog_name "$first"
  validate_binlog_name "$end"
  [[ "$digest" =~ ^[0-9a-f]{64}$ ]] || fail "invalid_archive_receipt"
  if [[ "$end" != "$last_offsite" ]]; then
    [[ "$previous" == "${last_offsite:-initial}" && ! "$first" > "$end" ]] || fail "stale_archive_receipt"
    archive_path="$(pending_path)" || fail "pending_archive_mismatch"
    echo "BINLOG_ARCHIVE_EMPTY=false"
    echo "BINLOG_ARCHIVE_PATH=$archive_path"
    echo "BINLOG_ARCHIVE_SHA256=$digest"
    echo "BINLOG_FILE_COUNT=$((10#${end#*.} - 10#${first#*.} + 1))"
    echo "BINLOG_FIRST_FILE=$first"
    echo "BINLOG_LAST_FILE=$end"
    echo "BINLOG_REUSED=true"
    exit 0
  fi
fi

container_status="$(docker inspect --format '{{.State.Status}}' "${MYSQL_CONTAINER}" 2>/dev/null)" \
  || fail "mysql_container_not_found"
[[ "${container_status}" == "running" ]] || fail "mysql_container_not_running"

mysql_root() {
  local sql="$1"
  docker exec "${MYSQL_CONTAINER}" sh -lc '
    if [ -n "${MYSQL_ROOT_PASSWORD:-}" ]; then
      password="$MYSQL_ROOT_PASSWORD"
    elif [ -n "${MYSQL_ROOT_PASSWORD_FILE:-}" ] && [ -r "$MYSQL_ROOT_PASSWORD_FILE" ]; then
      password="$(cat "$MYSQL_ROOT_PASSWORD_FILE")"
    else
      exit 64
    fi
    MYSQL_PWD="$password" exec mysql --batch --skip-column-names --user=root --execute="$1"
  ' sh "${sql}"
}

[[ "$(mysql_root "SELECT @@GLOBAL.log_bin;")" == "1" ]] || fail "mysql_binary_logging_disabled"
mysql_root "FLUSH BINARY LOGS;"
listing="$(mysql_root "SHOW BINARY LOGS;")" || fail "binlog_listing_failed"
mapfile -t binlogs < <(awk '{print $1}' <<<"$listing")
(( ${#binlogs[@]} >= 2 )) || fail "no_closed_binlog_available"

active_binlog="${binlogs[${#binlogs[@]}-1]}"
validate_binlog_name "${active_binlog}"
if [[ -n "$last_offsite" && "$active_binlog" < "$last_offsite" || "$active_binlog" == "$last_offsite" ]]; then
  fail "binlog_sequence_reset"
fi
expected=""
if [[ -n "$last_offsite" ]]; then expected=$((10#${last_offsite#*.} + 1)); fi
previous_number=0

archive_files=()
for binlog in "${binlogs[@]}"; do
  validate_binlog_name "${binlog}"
  number=$((10#${binlog#*.}))
  (( number > previous_number )) || fail "binlog_order_invalid"
  previous_number=$number
  if [[ -z "$last_offsite" || "$binlog" > "$last_offsite" ]]; then
    [[ -z "$expected" || "$number" == "$expected" ]] || fail "binlog_sequence_gap"
    expected=$((number + 1))
  fi
  [[ "${binlog}" == "${active_binlog}" ]] && continue
  if [[ -z "${last_offsite}" || "${binlog}" > "${last_offsite}" ]]; then
    archive_files+=("${binlog}")
  fi
done

if (( ${#archive_files[@]} == 0 )); then
  echo "BINLOG_ARCHIVE_EMPTY=true"
  echo "BINLOG_ACTIVE_FILE=${active_binlog}"
  exit 0
fi

previous_file="${last_offsite:-mysql-bin.000000}"
python3 -I -B "$(dirname -- "$0")/binlog-retention.py" "$BINLOG_ROOT" "${previous_file#*.}" \
  "${archive_files[0]#*.}" "${archive_files[-1]#*.}" <<<"$listing" || fail "binlog_capacity_check_failed"

temporary_dir="$(mktemp -d /tmp/repoguard-mysql-binlog.XXXXXX)"
partial_path=""
cleanup() {
  local exit_code=$?
  set +e
  [[ -n "${partial_path}" && -f "${partial_path}" ]] && rm -f -- "${partial_path}"
  case "${temporary_dir}" in
    /tmp/repoguard-mysql-binlog.*) rm -rf -- "${temporary_dir}" ;;
  esac
  unset BACKUP_ENCRYPTION_PASSWORD
  return "${exit_code}"
}
trap cleanup EXIT

for binlog in "${archive_files[@]}"; do
  docker cp "${MYSQL_CONTAINER}:/var/lib/mysql/${binlog}" "${temporary_dir}/${binlog}" >/dev/null
  [[ -s "${temporary_dir}/${binlog}" ]] || fail "copied_binlog_is_empty"
done

first_binlog="${archive_files[0]}"
last_binlog="${archive_files[${#archive_files[@]}-1]}"
timestamp="$(date -u +'%Y%m%dT%H%M%SZ')"
archive_name="repoguard-binlog-${first_binlog#mysql-bin.}-${last_binlog#mysql-bin.}-${timestamp}.tar.gz.enc"
archive_path="${BINLOG_ROOT}/${archive_name}"
partial_path="${BINLOG_ROOT}/.${archive_name}.partial"

tar -C "${temporary_dir}" -czf - -- "${archive_files[@]}" \
  | openssl enc -aes-256-cbc -salt -pbkdf2 -iter 200000 -md sha256 \
      -pass env:BACKUP_ENCRYPTION_PASSWORD -out "${partial_path}"
[[ -s "${partial_path}" ]] || fail "encrypted_binlog_archive_is_empty"
mv -- "${partial_path}" "${archive_path}"
partial_path=""
archive_sha256="$(sha256sum "${archive_path}" | cut -d ' ' -f 1)"
printf '%s  %s\n' "${archive_sha256}" "${archive_name}" >"${archive_path}.sha256"

printf '%s %s %s %s\n' "${last_offsite:-initial}" "$first_binlog" "$last_binlog" "$archive_sha256" >"$pending.tmp"
mv -- "$pending.tmp" "$pending"
echo "BINLOG_ARCHIVE_EMPTY=false"
echo "BINLOG_ARCHIVE_PATH=${archive_path}"
echo "BINLOG_ARCHIVE_SHA256=${archive_sha256}"
echo "BINLOG_FILE_COUNT=${#archive_files[@]}"
echo "BINLOG_FIRST_FILE=${first_binlog}"
echo "BINLOG_LAST_FILE=${last_binlog}"
echo "BINLOG_ACTIVE_FILE=${active_binlog}"
