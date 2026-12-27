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


def record(kind, outcome, cutoff=0):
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
    with tempfile.NamedTemporaryFile(mode='w', dir=ROOT, delete=False) as tmp:
        json.dump(dict(checked=now, passed=outcome == 'passed', cutoff=cutoff), tmp)
    os.chmod(tmp.name, 0o644)
    os.replace(tmp.name, ROOT / (kind + '.json'))


if __name__ == '__main__':
    record(sys.argv[1], sys.argv[2], int(sys.argv[3]) if len(sys.argv) == 4 else 0)
