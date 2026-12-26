#!/usr/bin/env python3
"""Fingerprint data in the pinned single-row mysqldump format, without storing SQL."""
import argparse
from contextlib import ExitStack
from decimal import Decimal
import hashlib
import heapq
import hmac
import json
import os
from pathlib import Path
import re
import sys
import tempfile

ALGORITHM = 'hmac-sha256-sorted-rows-v1'
MAX_LINE = 64 * 1024 * 1024
CHUNK_ROWS = 8192
MERGE_FAN_IN = 16
NAME = rb'[A-Za-z0-9_]+'
LOCK = re.compile(rb'LOCK TABLES `(' + NAME + rb')` WRITE;')
INSERT = re.compile(rb'INSERT INTO `(' + NAME + rb')` \((?:`(?:[^`]|``)+`(?:, )?)*\) VALUES (\(.*\));')
KEYS = re.compile(rb'/\*!40000 ALTER TABLE `(' + NAME + rb')` (?:DISABLE|ENABLE) KEYS \*/;')


def require(condition):
    if not condition:
        raise ValueError('unsupported_or_incomplete_dump')


class SqlBoundary:
    """Track SQL strings/comments so routine bodies cannot impersonate data sections."""
    def __init__(self):
        self.quote = None
        self.comment = False
        self.pending = False

    @property
    def ready(self):
        return self.quote is None and not self.comment and not self.pending

    def feed(self, line):
        i = 0
        while i < len(line):
            c = line[i:i + 1]
            pair = line[i:i + 2]
            if self.comment:
                if pair == b'*/':
                    self.comment = False
                    i += 2
                    continue
            elif self.quote:
                if c == b'\\':
                    i += 2
                    continue
                if c == self.quote:
                    if pair == c + c:
                        i += 2
                        continue
                    self.quote = None
            elif pair == b'/*':
                self.comment = True
                i += 2
                continue
            elif c == b'#' or (pair == b'--' and (i + 2 == len(line) or line[i + 2] <= 32)):
                break
            elif c in (b"'", b'"', b'`'):
                self.quote = c
                self.pending = True
            elif c == b';':
                self.pending = False
            elif not c.isspace():
                self.pending = True
            i += 1


def single_row(values, separators=None):
    """Dump literals may contain SQL-looking text, but never a second value tuple."""
    quote = None
    depth = 0
    i = 0
    while i < len(values):
        c = values[i:i + 1]
        if quote:
            if c == b'\\':
                i += 2
                continue
            if c == quote:
                if values[i:i + 2] == quote + quote:
                    i += 2
                    continue
                quote = None
        elif c in (b"'", b'"'):
            quote = c
        elif c == b',' and separators is not None:
            if len(separators) < 16:
                separators.append(i)
        elif c == b'(':
            depth += 1
            require(depth == 1 and i == 0)
        elif c == b')':
            depth -= 1
            require(depth == 0 and i == len(values) - 1)
        elif c in (b';', b'`') or values[i:i + 2] in (b'/*', b'--') or c == b'#':
            require(False)
        i += 1
    require(quote is None and depth == 0 and values.startswith(b'(') and values.endswith(b')'))


USAGE_COLUMNS = b'INSERT INTO `llm_usage_call` (' + b', '.join(
    b'`' + name + b'`' for name in (
        b'tenant_id call_key usage_month task_id attempt_id operation provider model_name request_fingerprint '
        b'status accounted_tokens accounted_cost pricing_json usage_json started_at settled_at').split()
) + b') VALUES '
LEGACY_KEYS = {b'promptTokens', b'completionTokens', b'totalTokens', b'legacyUnknown',
               b'legacyUnpriced', b'legacyEstimatedCost'}
MEMBER = re.compile(rb'\\?"([A-Za-z]+)\\?": (null|true|false|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?)')


def comparable_usage(text, values, commas):
    """Only replace a numeric literal in the exact flat V105 backfill shape."""
    prefix_size = len(text) - len(values) - 1
    if len(commas) != 15 or text[:prefix_size].replace(b', ', b',') != USAGE_COLUMNS.replace(b', ', b','):
        return None

    def field(index):
        return values[commas[index - 1] + 1:commas[index]]

    if (field(9) != b"'LEGACY'" or field(6) != b"'legacy'" or field(7) != b"'legacy'"
            or (field(5), field(1).split(b':', 1)[0]) not in (
                (b"'legacy_attempt'", b"'legacy-attempt"), (b"'legacy_task'", b"'legacy-task"))
            or not re.fullmatch(rb"'legacy-(?:attempt|task):[0-9]+'", field(1))):
        return None
    literal = field(13)
    if len(literal) > 1024 or not literal.startswith(b"'{") or not literal.endswith(b"}'"):
        return None
    fields = {}
    start = 2
    for part in literal[2:-2].split(b', '):
        match = MEMBER.fullmatch(part)
        if not match or match[1] in fields:
            return None
        fields[match[1]] = (start + match.start(2), match[2])
        start += len(part) + 2
    if fields.keys() != LEGACY_KEYS:
        return None
    offset, number = fields[b'legacyEstimatedCost']
    if number in (b'null', b'true', b'false') or len(number) > 64:
        return None
    # Fixed-point formatting is exact. Decimal.normalize() could round at context precision.
    exact = format(Decimal(number.decode('ascii')), 'f')
    if '.' in exact:
        exact = exact.rstrip('0').rstrip('.')
    pos = prefix_size + commas[12] + 1 + offset
    return text[:pos] + exact.encode('ascii') + text[pos + len(number):]


class SortedDigests:
    """External merge of keyed fixed-size hashes; duplicates retain their multiplicity."""
    def __init__(self, directory):
        self.directory = directory
        self.buffer = []
        self.parts = []
        self.serial = 0

    def new_path(self):
        self.serial += 1
        return self.directory / str(self.serial)

    def add(self, value):
        self.buffer.append(value)
        if len(self.buffer) == CHUNK_ROWS:
            self.flush()

    def flush(self):
        if self.buffer:
            path = self.new_path()
            with path.open('xb') as stream:
                stream.writelines(value.hex().encode('ascii') + b'\n' for value in sorted(self.buffer))
            self.parts.append(path)
            self.buffer.clear()

    def finish(self):
        self.flush()
        while len(self.parts) > 1:
            merged = []
            for offset in range(0, len(self.parts), MERGE_FAN_IN):
                group = self.parts[offset:offset + MERGE_FAN_IN]
                path = self.new_path()
                with ExitStack() as stack, path.open('xb') as target:
                    streams = [stack.enter_context(part.open('rb')) for part in group]
                    target.writelines(heapq.merge(*streams))
                for part in group:
                    part.unlink()
                merged.append(path)
            self.parts = merged
        digest = hashlib.sha256()
        if self.parts:
            with self.parts[0].open('rb') as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b''):
                    digest.update(block)
            self.parts.pop().unlink()
        return digest.hexdigest()


def table_names(manifest):
    require(manifest.stat().st_size <= 1024 * 1024)
    lines = manifest.read_bytes().splitlines()
    if lines == [b'__EMPTY__\t0']:
        return set()
    names = set()
    for line in lines:
        fields = line.split(b'\t')
        require(len(fields) == 2 and re.fullmatch(NAME, fields[0]) and fields[1].isdigit())
        require(fields[0] not in names)
        names.add(fields[0])
    require(names)
    return names


def changed_tables(reference, actual):
    """Report up to ten table positions or the single verified V105 exception."""
    require(reference.keys() == actual.keys())
    changed = [str(index) for index, name in enumerate(sorted(actual), 1)
               if reference[name] != actual[name]]
    if len(changed) == 1 and reference.get('llm_usage_call') != actual.get('llm_usage_call'):
        before, after = reference['llm_usage_call'], actual['llm_usage_call']
        if isinstance(before, list) and len(before) == 2 and before[0] != after[0] and before[1] == after[1]:
            return 'legacy_cost_equal'
    return ','.join(changed[:10]) or 'none'


def fingerprint(stream, expected, key, directory, tables=None):
    raw = hashlib.sha256()
    sorted_rows = SortedDigests(directory)
    boundary = SqlBoundary()
    delimiter = b';'
    active = None
    seen = set()
    rows = 0
    while True:
        line = stream.readline(MAX_LINE + 1)
        if not line:
            break
        require(len(line) <= MAX_LINE and line.endswith(b'\n'))
        raw.update(line)
        text = line.rstrip(b'\r\n')
        if active is not None:
            insert = INSERT.fullmatch(text)
            if insert:
                require(insert[1] == active)
                commas = [] if tables is not None and active == b'llm_usage_call' else None
                single_row(insert[2], commas)
                row = hmac.digest(key, b'R\0' + text, 'sha256')
                sorted_rows.add(row)
                if tables is not None:
                    table_rows.add(row)
                    if commas is not None:
                        comparable = comparable_usage(text, insert[2], commas)
                        usage_rows.add(row if comparable is None else hmac.digest(key, b'C\0' + comparable, 'sha256'))
                rows += 1
            elif text == b'UNLOCK TABLES;':
                if tables is not None:
                    strict = table_rows.finish()
                    tables[active.decode('ascii')] = [strict, usage_rows.finish()] if active == b'llm_usage_call' else strict
                active = None
            elif KEYS.fullmatch(text):
                require(KEYS.fullmatch(text)[1] == active)
            else:
                require(not text.strip())
            continue
        if boundary.ready and text.startswith(b'DELIMITER '):
            require(text in (b'DELIMITER ;', b'DELIMITER ;;'))
            delimiter = text[len(b'DELIMITER '):]
            continue
        lock = LOCK.fullmatch(text) if boundary.ready and delimiter == b';' else None
        if lock:
            active = lock[1]
            require(active in expected and active not in seen)
            seen.add(active)
            if tables is not None:
                table_dir = directory / 'table'
                table_dir.mkdir(exist_ok=True)
                table_rows = SortedDigests(table_dir)
                if active == b'llm_usage_call':
                    usage_dir = directory / 'usage'
                    usage_dir.mkdir()
                    usage_rows = SortedDigests(usage_dir)
            sorted_rows.add(hmac.digest(key, b'T\0' + active, 'sha256'))
            continue
        if boundary.ready and delimiter == b';':
            require(not text.startswith((b'INSERT ', b'REPLACE ', b'LOCK TABLES ', b'UNLOCK TABLES')))
        boundary.feed(line)
    require(active is None and boundary.ready and delimiter == b';' and seen == expected)
    return raw.hexdigest(), sorted_rows.finish(), rows, len(seen)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', type=Path, required=True)
    parser.add_argument('--temporary-directory', type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--save-tables', type=Path)
    mode.add_argument('--compare-tables', type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    try:
        key = os.environ['BACKUP_ENCRYPTION_PASSWORD'].encode('utf-8')
        require(len(key) >= 32)
        expected = table_names(args.manifest)
        with tempfile.TemporaryDirectory(prefix='data-digest-', dir=args.temporary_directory) as directory:
            by_table = {} if args.save_tables or args.compare_tables else None
            dump, data, rows, tables = fingerprint(sys.stdin.buffer, expected, key, Path(directory), by_table)
        summary = f'{ALGORITHM}\t{dump}\t{data}\t{rows}\t{tables}'
        if args.save_tables:
            with args.save_tables.open('x', encoding='ascii') as output:
                json.dump(by_table, output)
        elif args.compare_tables:
            reference = json.loads(args.compare_tables.read_text(encoding='ascii'))
            require(isinstance(reference, dict))
            summary += '\t' + changed_tables(reference, by_table)
        print(summary)
    except (OSError, ValueError, KeyError):
        print('ERROR=backup_data_digest_failed', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
