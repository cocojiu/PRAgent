"""Summarize redacted review stage events without exporting task or repository identifiers."""
import argparse
import json
from pathlib import Path
import re

STAGES = ('webhook', 'create', 'queue', 'diff_fetch', 'rules', 'model', 'db_write', 'comment', 'notification')
KEY = re.compile(r'[a-z0-9_-]{1,64}')


def integer(value, low, high):
    if type(value) is not int or not low <= value <= high:
        raise ValueError('invalid_number')
    return value


def summarize(events):
    durations = sorted(event['durationMs'] for event in events)
    size = len(durations)
    failures = sum(event['result'] == 'failed' for event in events)
    retries = sum(event['retry'] for event in events)
    stats = {f'p{p}Ms': durations[(size*p - 1)//100] if size else None for p in (50, 95, 99)}
    return dict(samples=size, failures=failures, retries=retries,
                failurePercent=round(100 * failures / size, 3) if size else None,
                retryPercent=round(100 * retries / size, 3) if size else None, **stats)


def report(data):
    events = data['events']
    if not isinstance(events, list) or not 1 <= len(events) <= 50000:
        raise ValueError('invalid_size')
    start = integer(data['startMs'], 1, 10**13)
    end = integer(data['endMs'], start + 1, start + 31 * 86400000)
    scope = data['scope']
    if not KEY.fullmatch(scope):
        raise ValueError('invalid_scope')
    seen = {}
    buckets = {key: [] for key in STAGES}
    for event in events:
        if not isinstance(event, dict) or set(event) != {
                'scope', 'task', 'event', 'stage', 'finishedMs', 'durationMs', 'result', 'retry'}:
            raise ValueError('invalid_fields')
        if (event['scope'] != scope or not KEY.fullmatch(event['task']) or not KEY.fullmatch(event['event'])
                or event['stage'] not in STAGES or event['result'] not in ('ok', 'failed')
                or type(event['retry']) is not bool):
            raise ValueError('invalid_event')
        integer(event['finishedMs'], start, end - 1)
        integer(event['durationMs'], 0, 31 * 86400000)
        key = event['task'], event['event']
        if key in seen:
            if seen[key] != event:
                raise ValueError('conflicting_delivery')
            continue
        seen[key] = event
        buckets[event['stage']].append(event)
    return dict(schema='review-stages-v1', startMs=start, endMs=end, duplicates=len(events) - len(seen),
                tasks=len({task for task, _ in seen}),
                stages={key: summarize(rows) for key, rows in buckets.items()})


def capture(raw, scope, start, end):
    import hashlib
    if not re.fullmatch(r'[1-9][0-9]{0,17}/[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}', scope):
        raise ValueError('invalid_scope')
    digest = hashlib.sha256(scope.encode()).hexdigest()
    events = []
    for line in raw.splitlines():
        if b' repoguard.stages - STAGE_V1 ' in line:
            line = line.split(b' repoguard.stages - ', 1)[1]
        if not line.startswith(b'STAGE_V1 '):
            continue
        _, identity, task, uid, stage, timestamp, elapsed, result, retry = line.decode('ascii').split()
        if identity != digest:
            raise ValueError('mixed_scope')
        if not re.fullmatch('[0-9a-f]{64}', task) or not re.fullmatch('[0-9a-f-]{36}', uid):
            raise ValueError('invalid_identity')
        if retry not in ('true', 'false') or not timestamp.isdecimal() or not elapsed.isdecimal():
            raise ValueError('invalid_stage_values')
        if start <= int(timestamp) < end:
            events.append(dict(scope=digest, task=task, event=uid, stage=stage, finishedMs=int(timestamp),
                               durationMs=int(elapsed), result=result, retry=retry == 'true'))
            if len(events) > 50000:
                raise ValueError('too_many_events')
    return report(dict(scope=digest, startMs=start, endMs=end, events=events))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input', type=Path)
    parser.add_argument('--capture', metavar='TENANT/OWNER/REPO')
    parser.add_argument('--start-ms', type=int)
    parser.add_argument('--end-ms', type=int)
    args = parser.parse_args()
    if (args.capture is None) != (args.start_ms is None) or (args.capture is None) != (args.end_ms is None):
        parser.error('capture requires scope, start and end')
    try:
        with args.input.open('rb') as stream:
            raw = stream.read(16 * 1024 * 1024 + 1)
        if len(raw) > 16 * 1024 * 1024:
            raise ValueError('input_too_large')
        result = (capture(raw, args.capture, args.start_ms, args.end_ms)
                  if args.capture is not None else report(json.loads(raw)))
        print(json.dumps(result, allow_nan=False))
    except (KeyError, TypeError, ValueError, OSError, RecursionError):
        parser.error('invalid stage report input')


if __name__ == '__main__':
    main()
