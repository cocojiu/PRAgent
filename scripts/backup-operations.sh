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
    install-and-verify|upgrade-legacy) ;;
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
legacy=(repoguard-mysql-backup.{service,timer})
if [[ "$operation" == upgrade-legacy ]]; then
    [[ ! -e "$current" && ! -L "$current" ]] || fail already_managed
    [[ "$(systemctl is-enabled repoguard-mysql-backup.timer)" == enabled ]] || fail legacy_timer_disabled
    systemctl is-active --quiet repoguard-mysql-backup.timer || fail legacy_timer_inactive
fi
for unit in "${units[@]}"; do
    target="/etc/systemd/system/$unit"
    if [[ "$operation" == upgrade-legacy && "$unit" == repoguard-mysql-backup.* ]]; then
        [[ -f "$target" && ! -L "$target" && "$(stat -c '%u:%a' "$target")" =~ ^0:(600|644)$ ]] ||
            fail unsafe_legacy_unit
        cmp -s "$target" "deploy/systemd/$unit" || fail unknown_legacy_unit
        [[ "$(systemctl show -p FragmentPath --value "$unit")" == "$target" &&
            "$(systemctl show -p NeedDaemonReload --value "$unit")" == no ]] || fail unexpected_legacy_unit
    elif [[ -e "$target" || -L "$target" ]]; then
        [[ -f "$target" && ! -L "$target" ]] && cmp -s "$target" "$current/$unit" || fail existing_unmanaged_unit
    elif [[ "$(systemctl show -p LoadState --value "$unit")" != not-found ]]; then
        fail existing_unmanaged_unit
    fi
    overrides=$(systemctl show -p DropInPaths --value "$unit")
    [[ -z "$overrides" ]] || fail unexpected_unit_override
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

rollback_legacy() {
    local result=$? failed=0 unit
    trap - EXIT ERR HUP INT TERM
    set +e
    if [[ "$(readlink "$current")" == "$candidate" ]]; then
        systemctl stop repoguard-mysql-backup.timer || failed=1
        if [[ -f /etc/systemd/system/repoguard-backup-monitor.timer ]]; then
            systemctl disable --now repoguard-backup-monitor.timer || failed=1
        fi
        rm -f -- /etc/systemd/system/repoguard-backup-monitor.{service,timer} || failed=1
        for unit in "${legacy[@]}"; do
            cp -p -- "$previous/$unit" "/etc/systemd/system/$unit" || failed=1
        done
        unlink "$current" || failed=1
        systemctl daemon-reload || failed=1
    fi
    systemctl start repoguard-mysql-backup.timer || failed=1
    systemctl is-active --quiet repoguard-mysql-backup.timer || failed=1
    if (( failed )); then fail rollback_incomplete; fi
    echo backup_operations=legacy_timer_restored >&2
    exit "$result"
}

if [[ "$operation" == upgrade-legacy ]]; then
    previous="$candidate/previous"
    snapshots="$root/backups/scheduled-mysql"
    [[ -d "$snapshots" && ! -L "$snapshots" && "$(stat -c '%u:%a' "$snapshots")" == 0:700 &&
        -f "$snapshots/.schedule.lock" && ! -L "$snapshots/.schedule.lock" ]] || fail unsafe_legacy_snapshots
    install -d -m 0700 "$previous/archives"
    for unit in "${legacy[@]}"; do
        cp -p -- "/etc/systemd/system/$unit" "$previous/"
    done
    trap rollback_legacy EXIT
    trap 'exit 1' HUP INT TERM
    systemctl stop repoguard-mysql-backup.timer
    [[ "$(systemctl show -p ActiveState --value repoguard-mysql-backup.service)" == inactive ]] ||
        fail legacy_backup_busy
    # Rotation unlinks files. Pin each original triplet before the first managed backup.
    (
        flock -n 8 || fail legacy_backup_busy
        verified=0
        for archive in "$snapshots"/*.sql.gz.enc; do
            for file in "$archive"{,.sha256}; do
                [[ -f "$file" && ! -L "$file" ]] || fail incomplete_legacy_archive
            done
            marker="$archive.verified.json"
            if [[ ! -e "$marker" && ! -L "$marker" ]]; then
                # A failed rehearsal can leave an encrypted pair. Never promote it to a verified snapshot.
                name=$(basename -- "$archive")
                [[ "$name" =~ ^repoguard-[0-9]{8}T[0-9]{6}Z\.sql\.gz\.enc$ ]] || fail unsafe_legacy_archive
                digest=$(sha256sum -- "$archive")
                [[ "$(cat -- "$archive.sha256")" == "${digest%% *}  $name" ]] || fail legacy_checksum_mismatch
                install -d -m 0700 "$previous/unverified"
                ln -- "$archive" "$archive.sha256" "$previous/unverified/"
                echo backup_operations=unverified_pair_preserved
                continue
            fi
            [[ -f "$marker" && ! -L "$marker" ]] || fail incomplete_legacy_archive
            ln -- "$archive" "$archive.sha256" "$marker" "$previous/archives/"
            verified=$((verified + 1))
        done
        (( verified > 0 )) || fail no_verified_legacy_archive
    ) 8<"$snapshots/.schedule.lock"
fi

# Test the exact candidate before switching units. Never copy the password.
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
trap - EXIT HUP INT TERM
