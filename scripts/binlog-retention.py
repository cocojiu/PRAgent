#!/usr/bin/env python3
"""Called under archive-prod-mysql-binlogs.sh's exclusive lock."""
import hashlib
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import time

NAME = re.compile(r'repoguard-binlog-([0-9]{6})-([0-9]{6})-[0-9]{8}T[0-9]{6}Z\.tar\.gz\.enc')
RESERVE = 512 * 1024**2


def single(path):
    info = path.lstat()
    return stat.S_ISREG(info.st_mode) and info.st_nlink == 1


def eligible(archive, last, now):
    match = NAME.fullmatch(archive.name)
    if not match or not match[1] <= match[2] < last:
        return False
    ack = Path(str(archive) + '.ack')
    checksum = Path(str(archive) + '.sha256')
    try:
        if not all(single(p) for p in (archive, ack, checksum)):
            return False
        if ack.stat().st_mtime > now - 7 * 86400 or ack.stat().st_size != 65 or checksum.stat().st_size > 256:
            return False
        digest = ack.read_text().strip()
        if not re.fullmatch('[0-9a-f]{64}', digest) or checksum.read_text() != f'{digest}  {archive.name}\n':
            return False
        result = hashlib.sha256()
        with archive.open('rb') as source:
            for block in iter(lambda: source.read(1024 * 1024), b''):
                result.update(block)
        return result.hexdigest() == digest
    except (OSError, ValueError):
        return False


def reserve(root, last, incoming, limit, clean):
    if not re.fullmatch('[0-9]{6}', last) or not 0 < incoming <= limit:
        raise ValueError('invalid_capacity')
    now = time.time()
    if clean:
        for archive in sorted(root.iterdir()):
            if eligible(archive, last, now):
                archive.unlink()
                Path(str(archive) + '.sha256').unlink()
                Path(str(archive) + '.ack').unlink()
    used = sum(p.lstat().st_size for p in root.iterdir())
    # Include staging copies, tar headers, compression overhead and metadata.
    bound = incoming + incoming // 50 + 1024 * 1024
    if used + bound > limit:
        raise ValueError('binlog_budget_exhausted')
    if shutil.disk_usage(root).free < RESERVE + bound + incoming or shutil.disk_usage('/tmp').free < RESERVE + incoming:
        raise ValueError('binlog_space_exhausted')


if __name__ == '__main__':
    root = Path(sys.argv[1])
    if (root.resolve() != root or Path('/opt/repoguard/backups') not in root.parents
            or root.stat().st_uid != os.geteuid() or root.stat().st_mode & 0o077):
        sys.exit('ERROR=unsafe_binlog_root')
    try:
        first, end = sys.argv[3:5]
        sizes = {line.split()[0]: int(line.split()[1]) for line in sys.stdin if line.strip()}
        incoming = sum(sizes[f'mysql-bin.{n:06d}'] + 2048
                       for n in range(int(first), int(end) + 1))
        reserve(root, sys.argv[2], incoming, int(os.environ.get('BINLOG_BUDGET_BYTES', 4 * 1024**3)),
                os.environ.get('BINLOG_PRUNE_ACKNOWLEDGED') == 'true')
    except (ValueError, IndexError, KeyError, OSError):
        sys.exit('ERROR=binlog_capacity_check_failed')
