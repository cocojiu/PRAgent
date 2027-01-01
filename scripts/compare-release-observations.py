"""Offline comparison of equal host windows and anonymized terminal review samples."""
import argparse
import json
import math
from pathlib import Path
import re

SERVICES = ('backend', 'backend-worker', 'edge', 'mysql', 'rabbitmq')


def number(value, maximum=10**12, integer=True):
    if type(value) not in ((int,) if integer else (int, float)) or not 0 <= value <= maximum:
        raise ValueError('invalid_metric')
    return value


def metrics(snapshot, group, hours):
    size = hours * 12
    windows = [row for row in snapshot['windows'] if row['hours'] == hours]
    if len(windows) != 1 or snapshot['stale'] is not False:
        raise ValueError('invalid_snapshot')
    window = windows[0]
    start = number(window['startSlot'])
    if (number(group['startSlot']) != start or number(snapshot['latest']['slot']) != start + size - 1
            or number(window['expected']) != size or number(window['sampled']) != size or number(window['missing'])):
        raise ValueError('incomplete_window')
    metrics = dict(edgeP95Ms=number(window['edgeP95Ms']), peakCpuPercent=number(window['peakCpuPercent'], 100, False),
                   minRamFreeMiB=number(window['minRamFreeMiB']))
    failures = {}
    for name in SERVICES:
        check = window['checks'][name]
        if sum(number(check[k]) for k in ('ok', 'failed', 'unknown')) != size or check['unknown']:
            raise ValueError('unknown_or_inconsistent_checks')
        failures[name + 'FailurePercent'] = check['failed']
        metrics[name + 'FailurePercent'] = 100 * check['failed'] / size
    rows = group['reviews']
    if not isinstance(rows, list) or not 20 <= len(rows) <= 10000:
        raise ValueError('invalid_sample_size')
    durations = []
    ids = set()
    for item in rows:
        key = item['id']
        if not re.fullmatch('[a-z0-9_-]{1,64}', key) or key in ids:
            raise ValueError('duplicate_or_invalid_id')
        ids.add(key)
        if not start <= number(item['slot']) < start + size or type(item['success']) is not bool:
            raise ValueError('invalid_review')
        duration = number(item['durationMs'], 86400000)
        if item['success']:
            durations.append(duration)
    if len(durations) < 20:
        raise ValueError('insufficient_successes')
    metrics['reviewP95Ms'] = sorted(durations)[math.ceil(.95 * len(durations)) - 1]
    metrics['reviewFailurePercent'] = 100 * (len(rows) - len(durations)) / len(rows)
    failures['reviewFailurePercent'] = len(rows) - len(durations)
    return metrics, ids, failures


def compare(before, after, evidence):
    hours = number(evidence['hours'])
    base, candidate = evidence['before'], evidence['after']
    cutover = number(evidence['cutoverSlot'])
    if hours not in (1, 6, 24):
        raise ValueError('invalid_period')
    for field, pattern in [('scope', '[a-z0-9_-]{1,64}'), ('revision', '[0-9a-f]{40}')]:
        if not all(re.fullmatch(pattern, group[field]) for group in (base, candidate)):
            raise ValueError('invalid_identity')
    if base['scope'] != candidate['scope'] or base['revision'] == candidate['revision']:
        raise ValueError('incompatible_groups')
    left, old_ids, old_failed = metrics(before, base, hours)
    right, new_ids, new_failed = metrics(after, candidate, hours)
    if old_ids & new_ids or not base['startSlot'] + hours * 12 <= cutover < candidate['startSlot']:
        raise ValueError('overlapping_samples_or_cutover')
    warnings = []
    changes = {}
    for key, value in left.items():
        delta = right[key] - value
        changes[key] = dict(before=value, after=right[key], delta=delta)
        if key.endswith('FailurePercent'):
            changes[key]['failed'] = [old_failed[key], new_failed[key]]
            worse = (new_failed[key] * len(old_ids) > old_failed[key] * len(new_ids)
                     if key == 'reviewFailurePercent' else new_failed[key] > old_failed[key])
        elif key == 'peakCpuPercent':
            worse = delta >= 10
        elif key == 'minRamFreeMiB':
            worse = delta < 0 and -delta >= .2 * value
        else:
            worse = delta > 0 and delta >= .2 * value
        if worse:
            warnings.append(key)
    return dict(precision=2, hours=hours, cutoverSlot=cutover, startSlots=[base['startSlot'], candidate['startSlot']],
                before=base['revision'], after=candidate['revision'],
                samples=[len(old_ids), len(new_ids)], metrics=changes, warnings=warnings)


def load(path):
    with path.open('rb') as stream:
        data = stream.read(4194305)
    if len(data) > 4194304:
        raise ValueError('input_too_large')
    return json.loads(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('before', 'after', 'evidence'):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    try:
        result = compare(load(args.before), load(args.after), load(args.evidence))
    except (OSError, ValueError, TypeError, KeyError, RecursionError, OverflowError):
        parser.error('invalid or insufficient release evidence')
    print(json.dumps(result, allow_nan=False))
    return 1 if result['warnings'] else 0


if __name__ == '__main__':
    raise SystemExit(main())
