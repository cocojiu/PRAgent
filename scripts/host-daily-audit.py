#!/usr/bin/env python3
"""Record a bounded, host-local audit of completed Beijing days."""
import argparse
from datetime import datetime, timedelta
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import time

spec = importlib.util.spec_from_file_location('host', Path(__file__).with_name('host-observation.py'))
host = importlib.util.module_from_spec(spec)
spec.loader.exec_module(host)


def receipt(state, day, now):
    first = int(datetime.combine(day, datetime.min.time(), tzinfo=host.ZONE).timestamp()) // 300
    seen = set()
    for row in state['rows']:
        slot = row['slot']
        if type(slot) is not int or slot in seen or slot > now // 300:
            raise ValueError('invalid_slot')
        if any(row[k] is not None and type(row[k]) is not bool for k in host.CHECKS):
            raise ValueError('invalid_check')
        seen.add(slot)
    gaps = [i for i in range(288) if first + i not in seen]
    summary = host.report(state, str(day), now)
    issues = [key for key, check in summary['checks'].items() if check['ok'] != summary['sampled']]
    return dict(day=summary, missingSlots=gaps, affected=issues, auditedAt=now,
                result='INCOMPLETE' if gaps else 'DEGRADED' if issues else 'OK')


def audit(directory, now, requested=None):
    yesterday = datetime.fromtimestamp(now, host.ZONE).date() - timedelta(days=1)
    day = datetime.strptime(requested, '%Y-%m-%d').date() if requested else yesterday
    oldest = yesterday - timedelta(days=30)
    if not oldest <= day <= yesterday or (requested and str(day) != requested):
        raise ValueError('outside_audit_window')
    archive = directory / 'host-daily-audit.json'
    source = directory / 'host-observation.json'
    for path in (archive, source):
        if path.is_symlink() or (path.exists() and path.stat().st_size > 1048576):
            raise ValueError('unsafe_file')
    history = json.loads(archive.read_bytes()) if archive.exists() else {}
    previous = history.get(str(day))
    if previous and previous['result'] != 'INCOMPLETE':
        return previous
    if day != yesterday:
        if previous:
            return previous
        raise ValueError('historical_receipt_unavailable')
    state = json.loads(source.read_bytes()) if source.exists() else {'rows': []}
    record = receipt(state, day, now)
    if previous and not set(record['missingSlots']) < set(previous['missingSlots']):
        return previous
    last = max(history, default=None)
    history = {k: v for k, v in history.items() if k >= str(oldest)}
    if history and max(history) > str(day):
        raise ValueError('clock_moved_backwards')
    if last:
        cursor = max(oldest, datetime.strptime(last, '%Y-%m-%d').date() + timedelta(days=1))
        while cursor < day:
            history[str(cursor)] = dict(result='MISSED', date=str(cursor))
            cursor += timedelta(days=1)
    history[str(day)] = record
    host.publish(archive, history)
    return record


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, default=Path('/opt/repoguard'))
    parser.add_argument('--date')
    args = parser.parse_args()
    directory = args.root / '.deploy-state'
    for folder in (args.root, directory):
        if folder.resolve(strict=True) != folder or folder.stat().st_uid != os.geteuid() or folder.stat().st_mode & 0o022:
            raise RuntimeError('unsafe_state_directory')
    fd = os.open(directory / 'host-daily-audit.lock', os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, 'r+') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        # The collector publishes snapshots with atomic rename.
        record = audit(directory, int(time.time()), args.date)
    print(json.dumps(record, separators=(',', ':')))
    return 0 if record['result'] == 'OK' else 2


if __name__ == '__main__':
    raise SystemExit(main())
