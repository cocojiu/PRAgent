"""Stage flat MySQL archives and require an unbroken log chain to the UTC cutoff."""
from datetime import datetime, timezone
import gzip
import os
from pathlib import Path
import re
import shutil
import struct
import sys
import tarfile

NAME = re.compile(r'mysql-bin\.[0-9]{6}')
# MySQL 8 Log_event_header: timestamp, type, server_id, event_size, next_position, flags.
HEADER = struct.Struct('<IBIIIH')


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def unpack(directory, stream):
    with gzip.GzipFile(fileobj=stream) as zipped:
        with tarfile.open(fileobj=zipped, mode='r|') as archive:
            for member in archive:
                require(NAME.fullmatch(member.name) and member.isreg() and not member.sparse,
                        'unexpected_binlog_member')
                path = directory / member.name
                if path.exists() or path.is_symlink():
                    require(not path.is_symlink() and path.is_file() and path.stat().st_size == member.size,
                            'duplicate_binlog')
                    with archive.extractfile(member) as src, path.open('rb') as existing:
                        while block := src.read(1024 * 1024):
                            require(existing.read(len(block)) == block, 'duplicate_binlog')
                        require(not existing.read(1), 'duplicate_binlog')
                    continue
                with archive.extractfile(member) as src, path.open('xb') as dst:
                    shutil.copyfileobj(src, dst)
        # Consume the gzip trailer even when tar ends before the compressed stream.
        while zipped.read(65536):
            pass


def covers(path, start, cutoff):
    size = path.stat().st_size
    boundary = False
    covered = False
    with path.open('rb') as stream:
        require(stream.read(4) == b'\xfebin', 'invalid_binlog_magic')
        while stream.tell() < size:
            offset = stream.tell()
            raw = stream.read(HEADER.size)
            require(len(raw) == HEADER.size, 'truncated_binlog_header')
            stamp, kind, _, length, end, _ = HEADER.unpack(raw)
            require(length >= HEADER.size and end == offset + length and end <= size,
                    'invalid_binlog_event_length')
            if offset == 4:
                require(kind == 15, 'missing_format_description')
            if offset < start:
                require(stamp < cutoff, 'cutoff_before_snapshot_position')
            else:
                boundary |= offset == start
                # mysqlbinlog ignores the datetime filter on the format description.
                if kind != 15 and stamp >= cutoff:
                    covered = True
            stream.seek(end)
    require(boundary, 'invalid_binlog_start_position')
    return covered


def plan(directory, first, position, stop):
    try:
        cutoff = datetime.strptime(stop, '%Y-%m-%d %H:%M:%S').replace(tzinfo=timezone.utc)
    except ValueError:
        raise ValueError('invalid_utc_cutoff') from None
    require(NAME.fullmatch(first) and (directory / first).is_file(), 'starting_binlog_not_found')
    number = int(first.split('.')[1])
    selected = []
    for name in sorted(p.name for p in directory.iterdir() if NAME.fullmatch(p.name) and p.name >= first):
        require(name == f'mysql-bin.{number:06d}', 'binlog_sequence_gap')
        selected.append(name)
        if covers(directory / name, position if name == first else 4, int(cutoff.timestamp())):
            return selected
        number += 1
    raise ValueError('binlog_cutoff_not_covered')


if __name__ == '__main__':
    os.umask(0o077)
    try:
        if sys.argv[1] == 'unpack':
            unpack(Path(sys.argv[2]), sys.stdin.buffer)
        else:
            print(*plan(Path(sys.argv[2]), sys.argv[3], int(sys.argv[4]), sys.argv[5]), sep='\n')
    except (OSError, EOFError, ValueError, tarfile.TarError) as error:
        reason = str(error) if isinstance(error, ValueError) and re.fullmatch('[a-z_]+', str(error)) else 'invalid_binlog_archive'
        print('ERROR=' + reason, file=sys.stderr)
        sys.exit(1)
