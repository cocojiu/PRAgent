#!/usr/bin/env bash
set -euo pipefail
trap 'echo "backup_operations_error_line=$LINENO" >&2' ERR
umask 077

operation="${1:-status}"
schema="${2:-}"
[[ "$schema" =~ ^[1-9][0-9]*$ ]] || exit 2
root=/opt/repoguard
base="$root/backup-operations"
current="$base/current"
script="$current/scripts/scheduled-mysql-backup.py"
units=(repoguard-{mysql-backup,backup-monitor}.{service,timer})
timers=(repoguard-{mysql-backup,backup-monitor}.timer)

fail() {
    echo "backup_operations=$1" >&2
    exit 1
}

inspect() {
    local timer failed=0
    for timer in "${timers[@]}"; do
        if systemctl is-active --quiet "$timer" && systemctl is-enabled --quiet "$timer"; then
            echo "$timer=enabled_active"
        else
            echo "$timer=inactive_or_disabled"
            failed=1
        fi
    done
    [[ -f "$script" ]] || fail managed_installation_missing
    python3 -B "$script" monitor || failed=1
    python3 -B "$script" check-release --schema "$schema" || failed=1
    return "$failed"
}

case "$operation" in
    status) inspect; exit ;;
    install-and-verify) ;;
    *) exit 2 ;;
esac

[[ "$EUID" == 0 ]] || fail root_required
[[ -f /etc/repoguard/backup-password && ! -L /etc/repoguard/backup-password ]] || fail credential_missing
[[ "$(stat -c '%u:%a' /etc/repoguard/backup-password)" =~ ^0:(400|600)$ ]] || fail credential_permissions
[[ "$(docker inspect --format '{{.State.Health.Status}}' repoguard-mysql)" == healthy ]] || fail mysql_not_healthy
for directory in "$root" "$base" "$root/backups" "$root/backup-status"; do
    [[ ! -L "$directory" ]] || fail unsafe_directory
    if [[ -e "$directory" ]]; then
        [[ -d "$directory" && "$(stat -c %u "$directory")" == 0 ]] || fail unsafe_directory
        (( (8#$(stat -c %a "$directory") & 0022) == 0 )) || fail unsafe_directory
    fi
done
[[ -d "$root" ]] || fail application_directory_missing
install -d -m 0700 "$base"
exec 9>"$root/.deploy.lock"
flock -n 9 || fail deployment_in_progress
for unit in "${units[@]}"; do
    target="/etc/systemd/system/$unit"
    if [[ -e "$target" || -L "$target" ]]; then
        [[ -f "$target" && ! -L "$target" ]] && cmp -s "$target" "$current/$unit" || fail existing_unmanaged_unit
    elif [[ "$(systemctl show -p LoadState --value "$unit")" != not-found ]]; then
        fail existing_unmanaged_unit
    fi
    [[ -z "$(systemctl show -p DropInPaths --value "$unit")" ]] || fail unexpected_unit_override
done
[[ -d "$root/backups" ]] || install -d -m 0700 "$root/backups"
[[ -d "$root/backup-status" ]] || install -d -m 0755 "$root/backup-status"
candidate=$(mktemp -d "$base/release.XXXXXXXX")
install -d -m 0700 "$candidate/scripts" "$candidate/migrations"
install -m 0700 scripts/{scheduled-mysql-backup.py,backup-prod-mysql.sh,backup-data-digest.py} "$candidate/scripts/"
install -m 0600 repoguard-backend/src/main/resources/db/migration/V*__*.sql "$candidate/migrations/"
for unit in "${units[@]}"; do
    sed -e "s|$root/scripts/|$current/scripts/|g" \
        -e "/^Environment=REPOGUARD_BACKUP_STATUS_PUBLISH=true$/a Environment=REPOGUARD_BACKUP_REHEARSAL=true\nEnvironment=MIGRATION_DIR=$current/migrations" \
        "deploy/systemd/$unit" > "$candidate/$unit"
    chmod 0644 "$candidate/$unit"
done
systemd-analyze verify "$candidate"/*.service "$candidate"/*.timer

# Test the exact candidate before switching any unit or timer. Never copy the password.
CREDENTIALS_DIRECTORY=/etc/repoguard MIGRATION_DIR="$candidate/migrations" \
    REPOGUARD_BACKUP_REHEARSAL=true REPOGUARD_BACKUP_STATUS_PUBLISH=true \
    python3 -B "$candidate/scripts/scheduled-mysql-backup.py" run
python3 -B "$candidate/scripts/scheduled-mysql-backup.py" check-release --schema "$schema"

ln -s "$candidate" "$candidate/next"
mv -Tf "$candidate/next" "$current"
for unit in "${units[@]}"; do
    install -m 0644 "$current/$unit" "/etc/systemd/system/$unit"
done
systemctl daemon-reload
systemctl enable --now "${timers[@]}"
inspect
