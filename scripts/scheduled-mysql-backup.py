#!/usr/bin/env python3
"""Encrypted MySQL snapshots with opt-in isolated restore and migration rehearsal."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import threading
import time

ROOT = Path('/opt/repoguard/backups/scheduled-mysql')
PUBLIC_STATUS_ROOT = Path('/opt/repoguard/backup-status')
NAME = re.compile(r'repoguard-[0-9]{8}T[0-9]{6}Z\.sql\.gz\.enc')
MAX_BYTES = 2 * 1024**3
RESERVE_BYTES = 512 * 1024**2


def digest(path):
    result = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            result.update(block)
    return result.hexdigest()


def atomic_json(path, value, mode=0o600):
    temporary = path.with_suffix('.json.partial')
    with temporary.open('w', encoding='utf-8') as stream:
        json.dump(value, stream, ensure_ascii=True, indent=2)
        stream.flush()
        os.fsync(stream.fileno())
    if mode is not None:
        temporary.chmod(mode)
    temporary.replace(path)


def public_metrics(state, verdict):
    now = int(time.time())
    metrics = {'sampled': now, 'free': shutil.disk_usage(ROOT).free}
    if verdict is not None:
        metrics.update(integrity=int(verdict == 'READY'), inspected=now)
    if type(state.get('rehearsedSchema')) is int and state.get('restoreVerified') is True:
        metrics['schema'] = state['rehearsedSchema']
    for kind in ('offsite', 'binlog', 'pitr'):
        receipt = read_projection(kind)
        checked, passed = receipt.get('checked'), receipt.get('passed')
        if type(checked) is int and 0 < checked <= now and type(passed) is bool:
            metrics[kind + 'At'] = checked
            metrics[kind + 'Ok'] = int(passed)
            if kind == 'pitr':
                history = receipt.get('history')
                if isinstance(history, list) and 0 < len(history) <= 30 and all(type(v) is bool for v in history):
                    metrics.update(drills=len(history), met=sum(history))
                fields = ('recoverySeconds', 'lossSeconds', 'rto', 'rpo')
                if passed and all(type(receipt.get(k)) is int and 0 <= receipt[k] < 2**53 for k in fields):
                    metrics.update({k: receipt[k] for k in fields})
            cutoff = receipt.get('cutoff')
            if kind == 'pitr' and passed and type(cutoff) is int and 0 < cutoff <= checked:
                metrics['cutoff'] = cutoff

    previous = read_projection('status').get('metrics')
    evidence = timer_evidence(state)
    metrics.update(scheduled_metrics(evidence, now))
    history = []
    if isinstance(previous, dict):
        for i in range(7):
            row = tuple(previous.get(k + str(i)) for k in ('at', 'size', 'space', 'duration'))
            if all(type(v) is int and 0 <= v < 2**53 for v in row) and 0 < row[0] <= now:
                history.append(row)
    if state.get('state') == 'success':
        end = state['finishedAtUnix']
        if not history or end > history[0][0]:
            history.insert(0, (end, state['archive']['bytes'], metrics['free'], end - state['startedAtUnix']))
    for i, row in enumerate(history[:7]):
        for key, value in zip(('at', 'size', 'space', 'duration'), row):
            metrics[key + str(i)] = value
    return metrics


def read_projection(name):
    path = PUBLIC_STATUS_ROOT / (name + '.json')
    try:
        if stat.S_ISREG(path.lstat().st_mode) and path.stat().st_size <= 65536:
            data = json.loads(path.read_bytes())
            if isinstance(data, dict):
                return data
    except (OSError, ValueError, RecursionError):
        pass
    return {}


def write_status(state):
    atomic_json(ROOT / 'status.json', state)
    publish_status(state)


def publish_status(state, verdict=None):
    if os.environ.get('REPOGUARD_BACKUP_STATUS_PUBLISH') != 'true':
        return
    try:
        if (PUBLIC_STATUS_ROOT.resolve() != PUBLIC_STATUS_ROOT or not PUBLIC_STATUS_ROOT.is_dir()
                or PUBLIC_STATUS_ROOT.stat().st_mode & 0o022):
            raise ValueError('unsafe_public_status_directory')
        public = {'scope': 'mysql-logical-snapshot',
                  'state': state.get('state') if state.get('state') in ('running', 'success', 'failed') else 'unknown'}
        for key in ('startedAtUnix', 'finishedAtUnix', 'retained'):
            if type(state.get(key)) is int and 0 < state[key] < 2**63:
                public[key] = state[key]
        if type(state.get('storageBudgetExceeded')) is bool:
            public['storageBudgetExceeded'] = state['storageBudgetExceeded']
        public['restoreVerified'] = state.get('state') == 'success' and state.get('restoreVerified') is True
        if state.get('reason') in ('backup_storage_budget_exhausted', 'backup_timeout', 'service_interrupted',
                                   'archive_checksum_mismatch', 'completed_backup_not_verified', 'backup_command_failed'):
            public['reason'] = state['reason']
        if isinstance(state.get('archive'), dict) and type(state['archive'].get('bytes')) is int:
            public['archive'] = {'bytes': state['archive']['bytes']}
        public['metrics'] = public_metrics(state, verdict)
        atomic_json(PUBLIC_STATUS_ROOT / 'status.json', public, mode=0o644)
    except Exception:
        # Failure of this optional projection must not prevent the actual backup or expose exception data.
        print('Backup status export unavailable', file=sys.stderr)


def catalog(candidate=None):
    """Only expose completed, paired, hash-verified archives; never expose credentials."""
    entries = []
    for path in sorted(ROOT.glob('*.sql.gz.enc')):
        marker = path.with_name(path.name + '.verified.json')
        if path != candidate and not marker.is_file():
            continue
        if marker.is_symlink():
            raise ValueError('unsafe_verification_marker')
        checksum = path.with_name(path.name + '.sha256')
        if not NAME.fullmatch(path.name) or path.is_symlink() or checksum.is_symlink():
            raise ValueError('unsafe_archive_path')
        fields = checksum.read_text(encoding='ascii').split()
        if len(fields) != 2 or fields[1] != path.name or not re.fullmatch('[a-f0-9]{64}', fields[0]):
            raise ValueError('invalid_archive_checksum')
        if digest(path) != fields[0]:
            raise ValueError('archive_checksum_mismatch')
        entries.append({'name': path.name, 'bytes': path.stat().st_size, 'sha256': fields[0]})
    return entries


def rehearsal_version(fields):
    if fields.get('RESTORE_VERIFIED') != 'true' or fields.get('MIGRATION_REHEARSAL') != 'true':
        raise ValueError('completed_backup_not_verified')
    values = [fields.get('MIGRATION_REHEARSAL_' + key, '') for key in ('FROM', 'TO', 'COUNT')]
    if not all(re.fullmatch('[0-9]{1,9}', value) for value in values):
        raise ValueError('completed_backup_not_verified')
    start, target, count = map(int, values)
    if start < 1 or target < start or (target == start) != (count == 0) or count > target - start:
        raise ValueError('completed_backup_not_verified')
    return target


FAILURE_STAGES = frozenset("""
    preflight source capacity dump archive snapshot_digest restore_capacity restore_start restore_ready
    restore_import restore_manifest restore_tables restore_digest schema migration restore_cleanup summary
""".split())
FAILURE_DETAILS = frozenset("""
    mysql_container_not_found mysql_container_not_running mysql_container_not_healthy
    invalid_source_statistics non_transactional_tables_present invalid_available_disk_space
    insufficient_backup_disk_space backup_path_already_exists encrypted_backup_is_empty
    encrypted_backup_checksum_failed encrypted_backup_stream_validation_failed
    backup_snapshot_data_digest_failed invalid_backup_snapshot_data_digest backup_snapshot_identity_mismatch
    invalid_available_memory insufficient_memory_for_isolated_restore isolated_mysql_exited_before_ready
    restore_decryption_failed restore_decompression_failed restore_import_failed
    isolated_mysql_readiness_timeout invalid_restored_table_count restored_table_count_mismatch
    restored_table_names_mismatch unsupported_restored_table_name isolated_table_check_command_failed
    isolated_table_check_count_mismatch isolated_table_check_failed restored_data_digest_failed
    restored_data_digest_algorithm_mismatch restored_snapshot_row_count_mismatch restored_manifest_row_count_mismatch
    restored_snapshot_table_count_mismatch restored_snapshot_data_mismatch invalid_restored_flyway_version
    invalid_migration_filename migration_directory_not_found
""".split())


def failure_diagnostics(fields):
    """Use the same allowlist for child output and untrusted records read by inspect-host."""
    stage = fields.get('stage')
    if not isinstance(stage, str) or stage not in FAILURE_STAGES:
        return {}
    result = {'stage': stage}
    detail = fields.get('detail')
    if isinstance(detail, str) and detail in FAILURE_DETAILS:
        result['detail'] = detail
    if stage == 'restore_import':
        codes = fields.get('codes')
        if (isinstance(codes, str) and re.fullmatch(r'[0-9]{1,3}(?:,[0-9]{1,3}){2}', codes)
                and all(int(value) <= 255 for value in codes.split(','))):
            result['codes'] = codes
        container = fields.get('container')
        if container in ('oom', 'exited', 'dead', 'running', 'restarting', 'paused', 'unknown'):
            result['container'] = container
    tables = fields.get('tables')
    if (stage == 'restore_digest' and result.get('detail') in
            ('restored_snapshot_data_mismatch', 'restored_snapshot_row_count_mismatch')
            and isinstance(tables, str) and re.fullmatch(r'[1-9][0-9]{0,5}(?:,[1-9][0-9]{0,5}){0,9}', tables)):
        result['tables'] = tables
    migration = fields.get('migration')
    if stage == 'migration' and isinstance(migration, str) and re.fullmatch('[1-9][0-9]{0,8}', migration):
        result['migration'] = migration
    return result


def run_backup():
    import fcntl  # Server operation is Linux-only; pull works on Windows too.
    os.umask(0o077)
    if ROOT.resolve() != ROOT or ROOT.is_symlink():
        raise ValueError('backup_root_must_not_be_symlink')
    ROOT.mkdir(parents=True, exist_ok=True, mode=0o700)
    if ROOT.stat().st_mode & 0o077:
        raise ValueError('backup_root_permissions_too_broad')
    with (ROOT / '.schedule.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError('backup_already_running') from None
        state = {'scope': 'mysql-logical-snapshot', 'restoreVerified': False,
                 'startedAtUnix': int(time.time()), 'state': 'running'}
        write_status(state)
        try:
            before = catalog()
            used = sum(p.stat().st_size for p in ROOT.iterdir() if p.is_file())
            if used >= MAX_BYTES or shutil.disk_usage(ROOT).free < RESERVE_BYTES:
                raise ValueError('backup_storage_budget_exhausted')
            credential = Path(os.environ['CREDENTIALS_DIRECTORY']) / 'backup-password'
            if credential.is_symlink() or credential.stat().st_mode & 0o077:
                raise ValueError('credential_permissions_too_broad')
            password = credential.read_bytes().rstrip(b'\r\n')
            if not 32 <= len(password) <= 4096 or b'\n' in password or b'\r' in password:
                raise ValueError('invalid_backup_password_format')
            verify = os.environ.get('REPOGUARD_BACKUP_REHEARSAL', 'false')
            if verify not in ('true', 'false'):
                raise ValueError('completed_backup_not_verified')
            env = dict(os.environ, BACKUP_ROOT=str(ROOT), VERIFY_RESTORE=verify, VERIFY_MIGRATIONS=verify)
            script = Path(__file__).resolve().with_name('backup-prod-mysql.sh')
            # No secrets in arguments or logs. Rehearsal uses the isolated restore in the same backup process.
            process = subprocess.Popen(['bash', str(script), '--password-stdin'], env=env,
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       stderr=subprocess.DEVNULL, start_new_session=True)
            try:
                output, _ = process.communicate(password + b'\n', timeout=900)
            except subprocess.TimeoutExpired:
                # Give the shell EXIT trap time to remove the isolated restore container and volume.
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.communicate(timeout=30)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.communicate()
                raise ValueError('backup_timeout') from None
            finally:
                del password
            if process.returncode:
                fields = dict(line.split('=', 1) for line in output[-1024:].decode('ascii', 'replace').splitlines()
                              if line.startswith('FAILED_') and '=' in line)
                diagnostics = failure_diagnostics({key: fields.get('FAILED_' + key.upper())
                                                   for key in ('stage', 'detail', 'migration', 'tables',
                                                               'codes', 'container')})
                state.update(diagnostics)
                for key, value in diagnostics.items():
                    print('backup_%s=%s' % (key, value), file=sys.stderr)
                raise ValueError('backup_command_failed')
            fields = dict(line.split('=', 1) for line in output.decode('utf-8').splitlines() if '=' in line)
            current = Path(fields.get('BACKUP_PATH', ''))
            if current.parent != ROOT or not NAME.fullmatch(current.name):
                raise ValueError('invalid_completed_backup_path')
            after = catalog(current)
            entry = next((item for item in after if item['name'] == current.name), None)
            if entry is None or entry['sha256'] != fields.get('BACKUP_SHA256'):
                raise ValueError('completed_backup_not_verified')
            if any(item['name'] == current.name for item in before):
                raise ValueError('backup_name_collision')
            if verify == 'true':
                schema = rehearsal_version(fields)
            atomic_json(current.with_name(current.name + '.verified.json'), entry)
            # Remove only older verified archives, after a new verified snapshot exists.
            # Bound both count and bytes, retaining at least the newest snapshot.
            retained = list(after)
            while len(retained) > 1 and (len(retained) > 7 or sum(x['bytes'] for x in retained) > MAX_BYTES):
                oldest = retained.pop(0)
                path = ROOT / oldest['name']
                if path.name == current.name or path.is_symlink() or digest(path) != oldest['sha256']:
                    raise ValueError('retention_candidate_changed')
                path.unlink()
                path.with_name(path.name + '.sha256').unlink()
                path.with_name(path.name + '.verified.json').unlink()
            if verify == 'true':
                state.update(rehearsedSchema=schema, restoreVerified=True)
            state.update(state='success', archive=entry, retained=len(retained),
                         storageBudgetExceeded=sum(x['bytes'] for x in retained) > MAX_BYTES)
        except Exception as error:
            # Never serialize an arbitrary exception: it may contain subprocess arguments or secrets.
            state.update(state='failed', error=type(error).__name__)
            if isinstance(error, ValueError) and re.fullmatch('[a-z_]+', str(error)):
                state['reason'] = str(error)
            raise
        finally:
            state['finishedAtUnix'] = int(time.time())
            write_status(state)


def finalize():
    """systemd runs this after interruption, including timeout/OOM, without marking an active run failed."""
    import fcntl
    if not ROOT.is_dir() or ROOT.resolve() != ROOT:
        return
    with (ROOT / '.schedule.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return
        status = ROOT / 'status.json'
        if status.is_file():
            state = json.loads(status.read_text(encoding='utf-8'))
            if state.get('state') == 'running':
                state.update(state='failed', reason='service_interrupted', finishedAtUnix=int(time.time()))
                write_status(state)


def bounded_command(args, output, limit, timeout):
    """Stream at most limit bytes; terminate stalled or oversized SSH responses."""
    process = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL)
    expired = threading.Event()
    def expire():
        expired.set()
        try:
            process.kill()
        except OSError:
            pass
    timer = threading.Timer(timeout, expire)
    timer.daemon = True
    timer.start()
    written = 0
    try:
        while True:
            block = process.stdout.read(min(64 * 1024, limit - written + 1))
            if not block:
                break
            if written + len(block) > limit:
                raise ValueError('remote_output_budget_exceeded')
            output.write(block)
            written += len(block)
        code = process.wait()
        if expired.is_set():
            raise ValueError('remote_command_timeout')
        if code:
            raise ValueError('remote_command_failed')
        return written
    finally:
        timer.cancel()
        if process.poll() is None:
            process.kill()
        process.wait()
        process.stdout.close()


def pull(host, destination):
    if not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9_.@-]*', host):
        raise ValueError('invalid_ssh_host_alias')
    destination = destination.absolute()
    if destination.resolve() != destination:
        raise ValueError('local_destination_must_not_be_linked')
    destination.mkdir(parents=True, exist_ok=True)
    ssh = ['ssh', '-o', 'BatchMode=yes', '-o', 'StrictHostKeyChecking=yes', '-o', 'ConnectTimeout=10', host]
    response = io.BytesIO()
    bounded_command(ssh + ['python3 /opt/repoguard/scripts/scheduled-mysql-backup.py catalog'],
                    response, 64 * 1024, 120)
    entries = json.loads(response.getvalue())
    if not isinstance(entries, list) or len(entries) > 100:
        raise ValueError('invalid_catalog')
    names, total = set(), 0
    for entry in entries:
        if not isinstance(entry, dict) or not all(key in entry for key in ('name', 'bytes', 'sha256')):
            raise ValueError('invalid_catalog_entry')
        name, size, expected = entry['name'], entry['bytes'], entry['sha256']
        if (not isinstance(name, str) or not isinstance(expected, str)
                or not NAME.fullmatch(name) or not re.fullmatch('[a-f0-9]{64}', expected) or name in names):
            raise ValueError('invalid_catalog_entry')
        if type(size) is not int or not 0 < size <= MAX_BYTES:
            raise ValueError('archive_exceeds_pull_budget')
        names.add(name)
        total += size
        if total > MAX_BYTES:
            raise ValueError('catalog_exceeds_pull_budget')
    copied = 0
    for entry in entries:
        name, size, expected = entry['name'], entry['bytes'], entry['sha256']
        target = destination / name
        if target.is_symlink():
            raise ValueError('local_archive_symlink')
        if target.exists():
            if target.stat().st_size != size or digest(target) != expected:
                raise ValueError('local_archive_mismatch')
            continue
        if shutil.disk_usage(destination).free < size + RESERVE_BYTES:
            raise ValueError('insufficient_local_space')
        metadata = target.with_name(name + '.json')
        if metadata.exists() or metadata.is_symlink():
            raise ValueError('local_metadata_already_exists')
        temporary = target.with_name(name + '.partial')
        owned = False
        try:
            with temporary.open('xb') as stream:
                owned = True
                bounded_command(ssh + ['cat -- ' + (ROOT / name).as_posix()], stream, size, 300)
                stream.flush()
                os.fsync(stream.fileno())
            if temporary.stat().st_size != size or digest(temporary) != expected:
                raise ValueError('download_checksum_mismatch')
            # Hard-link publication is atomic and fails if another process created the target.
            # Unsupported filesystems fail closed rather than falling back to an overwrite.
            os.link(temporary, target)
            with metadata.open('x', encoding='utf-8') as stream:
                json.dump({'name': name, 'bytes': size, 'sha256': expected}, stream)
            copied += 1
        finally:
            if owned:
                temporary.unlink(missing_ok=True)
    print(json.dumps({'verified': len(entries), 'copied': copied}))


def backup_status(max_age_hours=30):
    """Read only the bounded execution record; never decrypt, hash archives or inspect credentials."""
    now = int(time.time())
    result = {'scope': 'mysql-logical-snapshot', 'checkedAtUnix': now,
              'maxAgeHours': max_age_hours, 'restoreVerified': False,
              'archiveIntegrityChecked': False, 'processLivenessChecked': False,
              'timerEnabledChecked': False}
    path = ROOT / 'status.json'
    try:
        if ROOT.resolve() != ROOT:
            raise ValueError('unsafe_status_root')
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or getattr(info, 'st_file_attributes', 0) & 0x400:
            raise ValueError('unsafe_status_file')
        with path.open('rb') as stream:
            raw = stream.read(64 * 1024 + 1)
        if len(raw) > 64 * 1024:
            raise ValueError('status_size_exceeded')
        state = json.loads(raw)
        if not isinstance(state, dict) or state.get('scope') != 'mysql-logical-snapshot':
            raise ValueError('invalid_status_record')
        phase, started = state.get('state'), state.get('startedAtUnix')
        if phase not in ('running', 'failed', 'success') or type(started) is not int or not 0 < started <= now:
            raise ValueError('invalid_status_record')
        result.update(recordedState=phase, startedAtUnix=started)
        if phase == 'running':
            result.update(ageSeconds=now - started,
                          status='RUN_OVERRUN' if now - started > 16 * 60 else 'RUNNING_RECORDED')
            return result, 2 if result['status'] == 'RUN_OVERRUN' else 1
        finished = state.get('finishedAtUnix')
        if type(finished) is not int or not started <= finished <= now:
            raise ValueError('invalid_status_record')
        result.update(finishedAtUnix=finished, ageSeconds=now - finished)
        if phase == 'failed':
            reasons = {'backup_storage_budget_exhausted', 'credential_permissions_too_broad',
                       'invalid_backup_password_format', 'backup_timeout', 'backup_command_failed',
                       'invalid_completed_backup_path', 'completed_backup_not_verified',
                       'backup_name_collision', 'retention_candidate_changed', 'service_interrupted',
                       'unsafe_verification_marker', 'unsafe_archive_path', 'invalid_archive_checksum',
                       'archive_checksum_mismatch'}
            result.update(status='FAILED', reason=state.get('reason') if state.get('reason') in reasons else 'unspecified_failure')
            if result['reason'] == 'backup_command_failed':
                result.update(failure_diagnostics(state))
            return result, 2
        archive = state.get('archive')
        if (not isinstance(archive, dict) or not isinstance(archive.get('name'), str)
                or not NAME.fullmatch(archive['name']) or type(archive.get('bytes')) is not int
                or archive['bytes'] <= 0 or not isinstance(archive.get('sha256'), str)
                or not re.fullmatch('[a-f0-9]{64}', archive['sha256'])
                or type(state.get('storageBudgetExceeded')) is not bool
                or type(state.get('retained')) is not int or not 1 <= state['retained'] <= 100):
            raise ValueError('invalid_status_record')
        result.update(archive={key: archive[key] for key in ('name', 'bytes', 'sha256')},
                      retained=state['retained'], storageBudgetExceeded=state['storageBudgetExceeded'])
        schema = state.get('rehearsedSchema')
        if state.get('restoreVerified') is True and type(schema) is int and schema > 0:
            result.update(restoreVerified=True, rehearsedSchema=schema)
        result['status'] = ('STORAGE_LIMIT' if state['storageBudgetExceeded'] else
                            'STALE' if now - finished > max_age_hours * 3600 else 'SUCCESS_RECORDED')
        return result, 0 if result['status'] == 'SUCCESS_RECORDED' else 2
    except FileNotFoundError:
        result['status'] = 'MISSING'
    except (ValueError, TypeError, OSError):
        result['status'] = 'UNREADABLE_OR_INVALID'
    return result, 2


def release_check(schema):
    """Read a stable record and rehash the exact archive validated by the backup process."""
    import fcntl
    if ROOT.resolve() != ROOT or ROOT.stat().st_mode & 0o077:
        return 'UNSAFE_BACKUP_DIRECTORY'
    with (ROOT / '.schedule.lock').open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
        return verify_snapshot(schema)


def verify_snapshot(schema):
    record, code = backup_status()
    if code:
        return record['status']
    if not record['restoreVerified']:
        return 'RESTORE_NOT_VERIFIED'
    if record['rehearsedSchema'] != schema:
        return 'SCHEMA_MISMATCH'
    return verify_archive(record['archive'])


def verify_archive(entry):
    path = ROOT / entry['name']
    marker = path.with_name(path.name + '.verified.json')
    if not marker.is_file() or marker.is_symlink() or marker.stat().st_size > 4096:
        return 'INVALID_MARKER'
    if json.loads(marker.read_bytes()) != entry:
        return 'INVALID_MARKER'
    if (not path.is_file() or path.is_symlink() or path.stat().st_size != entry['bytes']
            or digest(path) != entry['sha256']):
        return 'ARCHIVE_MISMATCH'
    return 'READY'


def unit_state(unit):
    """Keep arbitrary systemd output, including command arguments, out of workflow logs."""
    try:
        result = subprocess.run(
            ['systemctl', 'show', '--no-pager', '-p', 'LoadState,ActiveState,UnitFileState,ExecStart', unit],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, timeout=10)
        fields = dict(line.split('=', 1) for line in result.stdout.decode('utf-8', 'replace').splitlines() if '=' in line)
    except (OSError, subprocess.TimeoutExpired):
        return 'unknown'
    if fields.get('LoadState') == 'not-found':
        return 'missing'
    if result.returncode or fields.get('LoadState') != 'loaded':
        return 'unknown'
    if unit.endswith('.timer'):
        enabled = fields.get('UnitFileState') == 'enabled'
        active = fields.get('ActiveState') == 'active'
        return ('enabled' if enabled else 'not_enabled') + ('_active' if active else '_inactive')
    command = fields.get('ExecStart', '')
    if '/opt/repoguard/backup-operations/current/scripts/scheduled-mysql-backup.py run ' in command:
        return 'managed'
    if '/opt/repoguard/scripts/scheduled-mysql-backup.py run ' in command:
        return 'legacy'
    return 'unrecognized'


def inventory_unverified(root, operations, *, verify=False):
    """Count unmarked archive pairs once across active and historical hard links."""
    files = {}
    archives = set()
    links = {}
    active_files = set()
    digests = {}
    failed = set()
    entries = 0
    active_bytes = 0

    def scan(folder):
        nonlocal entries
        with os.scandir(folder) as items:
            for item in items:
                entries += 1
                if entries > 4096:
                    raise ValueError('inventory_limit')
                yield Path(item.path)

    def directory(path):
        if path.resolve() != path or not stat.S_ISDIR(path.lstat().st_mode):
            raise ValueError('unsafe_directory')

    def include(folder, active):
        nonlocal active_bytes
        directory(folder)
        for archive in scan(folder):
            info = archive.lstat()
            if not stat.S_ISREG(info.st_mode):
                raise ValueError('unsafe_inventory_entry')
            if active:
                active_bytes += info.st_size
            if not archive.name.endswith('.sql.gz.enc'):
                if verify and archive.name.endswith('.sql.gz.enc.sha256'):
                    counterpart = archive.with_suffix('')
                    if not NAME.fullmatch(counterpart.name) or not stat.S_ISREG(counterpart.lstat().st_mode):
                        raise ValueError('orphan_checksum')
                continue
            if not NAME.fullmatch(archive.name):
                raise ValueError('unexpected_name')
            if active:
                try:
                    marker = archive.with_name(archive.name + '.verified.json').lstat()
                except FileNotFoundError:
                    pass
                else:
                    if not stat.S_ISREG(marker.st_mode):
                        raise ValueError('unexpected_marker')
                    continue
            checksum = archive.with_name(archive.name + '.sha256')
            archive_id = (info.st_dev, info.st_ino)
            for member in (archive, checksum):
                info = member.lstat()
                if not stat.S_ISREG(info.st_mode):
                    raise ValueError('unexpected_entry')
                identity = (info.st_dev, info.st_ino)
                if member == archive:
                    archives.add(identity)
                if active:
                    active_files.add(identity)
                links[identity] = links.get(identity, 0) + 1
                if not info.st_ino or links[identity] > info.st_nlink:
                    raise ValueError('unstable_inventory')
                files[identity] = info
            if verify:
                if archive_id not in digests:
                    digests[archive_id] = digest(archive)
                expected = (digests[archive_id] + '  ' + archive.name).encode('ascii')
                with checksum.open('rb') as stream:
                    actual = stream.read(len(expected) + 2)
                if actual not in (expected, expected + b'\n') or not files[archive_id].st_size:
                    failed.add(archive_id)

    include(root, True)
    try:
        directory(operations)
    except FileNotFoundError:
        pass
    else:
        for release in scan(operations):
            if not re.fullmatch(r'release\.[A-Za-z0-9]{8}', release.name):
                continue
            directory(release)
            previous = release / 'previous'
            retained = previous / 'unverified'
            try:
                directory(previous)
                directory(retained)
            except FileNotFoundError:
                continue
            include(retained, False)
    result = dict(inventory='OK', activeBytes=active_bytes,
                  budgetRemainingBytes=max(0, MAX_BYTES - active_bytes),
                  filesystemFreeBytes=shutil.disk_usage(root).free,
                  unverifiedPairs=len(archives), unverifiedLogicalBytes=sum(v.st_size for v in files.values()),
                  unverifiedSharedFiles=sum(v.st_nlink > 1 for v in files.values()))
    # Only the last link can release blocks. Links outside this inventory must survive both scenarios.
    covered = {key for key, info in files.items() if links[key] == info.st_nlink}
    history_only = covered - active_files
    result.update(unverifiedHistoryOnlyFiles=len(history_only), unverifiedExternalFiles=len(files) - len(covered))
    if verify:
        result.update(checksummedPairs=len(digests), checksumFailures=len(failed))
    if hasattr(root.stat(), 'st_blocks'):
        def allocated(keys):
            return sum(files[key].st_blocks * 512 for key in keys)
        result.update(unverifiedAllocatedBytes=allocated(files),
                      unverifiedHistoryOnlyBytes=allocated(history_only),
                      unverifiedAllKnownBytes=allocated(covered))
    return result


def inspect_record(max_age_hours=30, *, inventory=True):
    """Bind a successful integrity check to the record read under the same shared lock."""
    import fcntl
    record, code = backup_status(max_age_hours)
    try:
        if (ROOT.resolve() != ROOT or ROOT.stat().st_mode & 0o077
                or not stat.S_ISREG((ROOT / '.schedule.lock').lstat().st_mode)):
            return record, code, 'UNSAFE_BACKUP_DIRECTORY'
        with (ROOT / '.schedule.lock').open('rb') as lock:
            fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)
            record, code = backup_status(max_age_hours)
            verdict = verify_archive(record['archive']) if 'archive' in record else 'NOT_CHECKED'
            if not inventory:
                if record.get('recordedState') == 'success' and 'archive' in record:
                    publish_status(dict(record, state='success'), verdict)
                elif record.get('status') == 'FAILED':
                    publish_status(dict(record, state='failed'), verdict)
                return record, code, verdict
            try:
                record.update(inventory_unverified(ROOT, ROOT.parent.parent / 'backup-operations'))
            except (OSError, ValueError, RuntimeError):
                record['inventory'] = 'UNAVAILABLE'
            return record, code, verdict
    except (OSError, ValueError, TypeError, RuntimeError):
        return record, code, 'BUSY_OR_UNREADABLE'


def scheduled_metrics(evidence, now):
    """Daily 20:00 Asia/Shanghai (12:00 UTC), including jitter and a 30-minute grace window."""
    due = (now - 43200) // 86400 * 86400 + 43200
    result = dict(timerDue=due, timerChecked=now, timerResult=0)
    trigger = evidence.get('timerTriggeredAtUnix')
    if type(trigger) is not int or not 0 <= trigger <= now:
        return result
    result['timerAt'] = trigger
    if trigger < due:
        result['timerResult'] = 3 if now >= due + 1800 else 5
    else:
        result['timerResult'] = {'MATCHED': 1, 'FAILED': 2, 'RUNNING': 4}.get(evidence.get('timerRun'), 0)
    return result


def timer_evidence(record):
    """Correlate a timer trigger with the last completed service and snapshot, without claiming causation."""
    manager = 'org.freedesktop.systemd1'
    unit = '/org/freedesktop/systemd1/unit/repoguard_2dmysql_2dbackup_2e'

    def properties(kind, names, interface=None):
        output = subprocess.run(
            ['busctl', '--system', '--no-pager', 'get-property', manager, unit + kind.lower(),
             manager + '.' + (interface or kind), *names], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            stdin=subprocess.DEVNULL, check=True, timeout=5).stdout.decode('ascii').splitlines()
        if len(output) != len(names):
            raise ValueError('invalid_property_count')
        return output

    def number(line, signature):
        if not re.fullmatch(signature + ' [0-9]{1,18}', line):
            raise ValueError('invalid_property')
        return int(line.split()[1])

    evidence = {'timerRun': 'UNCONFIRMED'}
    try:
        trigger = number(properties('Timer', ['LastTriggerUSec'])[0], 't')
        if trigger == 0:
            evidence['timerTriggeredAtUnix'] = 0
            return evidence
        if trigger > time.time_ns() // 1000:
            return evidence
        evidence['timerTriggeredAtUnix'] = trigger // 1000000
        # ExecMainExitTimestamp can be available while ExecStopPost is still running.
        active = properties('Service', ['ActiveState'], 'Unit')[0]
        if active == 's "activating"' and record.get('state') == 'running':
            start = number(properties('Service', ['ExecMainStartTimestamp'])[0], 't')
            if (trigger <= start <= trigger + 60_000_000
                    and start // 1000000 <= record.get('startedAtUnix', 0) <= time.time()):
                evidence['timerRun'] = 'RUNNING'
            return evidence
        if active not in ('s "inactive"', 's "failed"'):
            return evidence
        start, end, code, status, result = properties('Service', [
            'ExecMainStartTimestamp', 'ExecMainExitTimestamp', 'ExecMainCode', 'ExecMainStatus', 'Result'])
        start, end = number(start, 't'), number(end, 't')
        if not (trigger <= start <= end <= time.time_ns() // 1000 and start - trigger <= 60_000_000):
            return evidence
        exit_status = number(status, 'i')
        if number(code, 'i') != 1 or exit_status > 255:
            return evidence
        evidence['serviceExitStatus'] = exit_status
        if active == 's "failed"' or result != 's "success"' or exit_status:
            evidence['timerRun'] = 'FAILED'
        elif (record.get('status') == 'SUCCESS_RECORDED'
              and start // 1000000 <= record.get('startedAtUnix', 0)
              <= record.get('finishedAtUnix', 0) <= end // 1000000):
            evidence['timerRun'] = 'MATCHED'
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    return evidence


def inspect_host(schema):
    """Report the latest private record even on pre-managed installations. Never run host scripts."""
    service = unit_state('repoguard-mysql-backup.service')
    print('backup_service=' + service)
    healthy = service == 'managed'
    for timer in ('repoguard-mysql-backup.timer', 'repoguard-backup-monitor.timer'):
        state = unit_state(timer)
        print(timer + '=' + state)
        healthy = healthy and state == 'enabled_active'
    record, code, verdict = inspect_record()
    for key, value in timer_evidence(record).items():
        print('backup_%s=%s' % (key, value))
    print('backup_record=' + record['status'])
    print('backup_inventory=' + record.get('inventory', 'UNAVAILABLE'))
    for key in ('unverifiedPairs', 'unverifiedLogicalBytes', 'unverifiedAllocatedBytes',
                'unverifiedSharedFiles', 'unverifiedHistoryOnlyFiles', 'unverifiedExternalFiles',
                'unverifiedHistoryOnlyBytes', 'unverifiedAllKnownBytes', 'activeBytes',
                'budgetRemainingBytes', 'filesystemFreeBytes'):
        if key in record:
            print('backup_%s=%d' % (key, record[key]))
    for key in ('startedAtUnix', 'finishedAtUnix', 'ageSeconds', 'retained', 'rehearsedSchema', 'reason',
                'stage', 'detail', 'migration', 'tables', 'codes', 'container'):
        if key in record:
            print('backup_%s=%s' % (key, record[key]))
    print('backup_rehearsal=' + ('verified' if record['restoreVerified'] else 'unconfirmed'))
    print('backup_archive=' + ('VERIFIED' if verdict == 'READY' else verdict))
    ready = not code and verdict == 'READY' and record.get('rehearsedSchema') == schema
    print('backup_snapshot=' + ('READY' if ready else 'NOT_READY'))
    return 0 if healthy and ready else 2


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['run', 'catalog', 'pull', 'finalize', 'status', 'check-release', 'monitor', 'inspect-host'])
    parser.add_argument('--schema', type=int)
    parser.add_argument('--max-age-hours', type=int, default=30, help='Status freshness threshold, 1 to 168 hours (default: 30)')
    parser.add_argument('--host', help='Existing OpenSSH config alias; strict host verification is required')
    parser.add_argument('--destination', type=Path)
    args = parser.parse_args()
    if not 1 <= args.max_age_hours <= 168:
        parser.error('--max-age-hours must be between 1 and 168')
    if args.command in ('check-release', 'inspect-host'):
        if not args.schema or args.schema < 1:
            parser.error('a positive --schema is required')
        if args.command == 'inspect-host':
            return inspect_host(args.schema)
        try:
            verdict = release_check(args.schema)
        except (OSError, ValueError, TypeError):
            verdict = 'BACKUP_BUSY_OR_UNREADABLE'
        print('backup_release_check=' + verdict)
        return 0 if verdict == 'READY' else 2
    if args.command == 'monitor':
        record, code, verdict = inspect_record(args.max_age_hours, inventory=False)
        reason = record['status']
        if not code and not record['restoreVerified']:
            reason, code = 'RESTORE_NOT_VERIFIED', 2
        elif not code and verdict != 'READY':
            reason, code = verdict, 2
        print('backup_monitor=' + reason)
        return 2 if code == 2 else 0
    if args.command == 'status':
        result, code = backup_status(args.max_age_hours)
        print(json.dumps(result))
        return code
    elif args.command == 'run':
        run_backup()
    elif args.command == 'finalize':
        finalize()
    elif args.command == 'catalog':
        if ROOT.resolve() != ROOT or not ROOT.is_dir():
            raise ValueError('backup_root_unavailable')
        print(json.dumps(catalog()))
    else:
        if not args.host or not args.destination:
            parser.error('pull requires --host and --destination')
        pull(args.host, args.destination)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except Exception as error:
        print('Backup operation failed: ' + type(error).__name__, file=sys.stderr)
        sys.exit(1)
