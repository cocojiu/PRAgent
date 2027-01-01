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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input', type=Path)
    args = parser.parse_args()
    try:
        with args.input.open('rb') as stream:
            raw = stream.read(16 * 1024 * 1024 + 1)
        if len(raw) > 16 * 1024 * 1024:
            raise ValueError('input_too_large')
        print(json.dumps(report(json.loads(raw)), allow_nan=False))
    except (KeyError, TypeError, ValueError, OSError, RecursionError):
        parser.error('invalid stage report input')


if __name__ == '__main__':
    main()
