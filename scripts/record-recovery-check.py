#!/usr/bin/env python3
"""Publish only fixed, non-sensitive verification receipts to the dashboard."""
import json
import os
from pathlib import Path
import stat
import sys
import tempfile
import time

ROOT = Path('/opt/repoguard/backup-status')


def record(kind, outcome, cutoff=0, *timing):
    now = int(time.time())
    if kind not in ('offsite', 'binlog', 'pitr') or outcome not in ('passed', 'failed'):
        raise ValueError('invalid_receipt')
    if kind == 'pitr' and outcome == 'passed':
        if not 0 < cutoff <= now:
            raise ValueError('invalid_cutoff')
    elif cutoff:
        raise ValueError('unexpected_cutoff')
    mode = ROOT.lstat().st_mode
    if ROOT.resolve() != ROOT or not stat.S_ISDIR(mode) or mode & 0o022:
        raise ValueError('unsafe_status_root')
    data = dict(checked=now, passed=outcome == 'passed', cutoff=cutoff)
    if timing:
        if kind != 'pitr' or len(timing) != 4 or outcome != 'passed':
            raise ValueError('invalid_measurement')
        incident, restored, rto, rpo = timing
        if not cutoff <= incident <= restored <= now or rto <= 0 or rpo < 0:
            raise ValueError('invalid_measurement')
        data.update(recoverySeconds=restored-incident, lossSeconds=incident-cutoff, rto=rto, rpo=rpo)
    if kind == 'pitr':
        path = ROOT / 'pitr.json'
        history = []
        if path.exists():
            if not stat.S_ISREG(path.lstat().st_mode) or path.stat().st_size > 4096:
                raise ValueError('invalid_history')
            history = json.loads(path.read_bytes()).get('history', [])
            if not isinstance(history, list) or any(type(v) is not bool for v in history):
                raise ValueError('invalid_history')
        if timing or outcome == 'failed':
            history.append(bool(timing) and restored-incident <= rto and incident-cutoff <= rpo)
        data['history'] = history[-30:]
    with tempfile.NamedTemporaryFile(mode='w', dir=ROOT, delete=False) as tmp:
        json.dump(data, tmp)
    os.chmod(tmp.name, 0o644)
    os.replace(tmp.name, ROOT / (kind + '.json'))


if __name__ == '__main__':
    record(sys.argv[1], sys.argv[2], *map(int, sys.argv[3:]))
