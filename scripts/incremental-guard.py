#!/usr/bin/env python3
"""Evaluate paired aggregate evidence. Never create or restore a permit."""
import argparse
import json
import os
from pathlib import Path
import stat
import time


def require(condition):
    if not condition:
        raise ValueError('invalid evidence')


def unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs))
    return result


def number(value):
    require(type(value) is int and 0 <= value <= 10**16)
    return value


def reason(report, now):
    require(isinstance(report, dict))
    if number(report['tenantViolations']):
        return 'tenant_boundary'
    if number(report['newConfirmedHighRiskMisses']):
        return 'high_risk_miss'
    require(0 <= now - number(report['observedAt']) < 300)
    base, trial = report['full'], report['incremental']
    for arm in (base, trial):
        require(isinstance(arm, dict))
        for key in ('cohort', 'model', 'currency'):
            require(isinstance(arm[key], str) and arm[key].strip() and arm[key] == base[key])
        size = number(arm['samples'])
        require(number(arm['parsed']) <= size and number(arm['fallback']) <= size)
        if size:
            require(number(arm['p95Ms']) > 0)
            number(arm['costMicros'])
    a, b = base['samples'], trial['samples']
    if min(a, b) < 30:
        return 'warming'
    if 20 * (base['parsed'] * b - trial['parsed'] * a) > a * b:
        return 'parse_drop'
    if 20 * (trial['fallback'] * a - base['fallback'] * b) > a * b:
        return 'fallback_rise'
    if 10 * trial['p95Ms'] > 13 * base['p95Ms']:
        return 'latency_rise'
    if 5 * trial['costMicros'] * a > 6 * base['costMicros'] * b:
        return 'cost_rise'
    return 'healthy'


def evaluate(path, now):
    try:
        info = path.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_size <= 16384)
        with path.open('rb') as stream:
            data = stream.read(16385)
        require(len(data) <= 16384)
        return reason(json.loads(data, object_pairs_hook=unique), now)
    except (OSError, TypeError, ValueError, KeyError, RecursionError):
        return 'invalid_or_stale'


def enforce(directory, decision):
    info = directory.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o022)
    permit = directory / 'incremental.permit'
    blocked = directory / 'incremental.blocked'
    if not permit.exists():
        return 'disabled'
    require(stat.S_ISREG(permit.lstat().st_mode))
    if decision in ('healthy', 'warming') and not os.path.lexists(blocked):
        return 'unchanged'
    os.replace(permit, blocked)
    return 'revoked'


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('report', type=Path)
    parser.add_argument('--enforce', action='store_true')
    args = parser.parse_args()
    decision = evaluate(args.report, int(time.time()))
    action = enforce(Path('/run/repoguard'), decision) if args.enforce else 'dry_run'
    print(json.dumps(dict(decision=decision, action=action)))
    raise SystemExit(2 if action == 'dry_run' and decision not in ('healthy', 'warming') else 0)
