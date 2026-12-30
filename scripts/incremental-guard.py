#!/usr/bin/env python3
"""Evaluate paired aggregate evidence. Never create or restore a permit."""
import argparse
import json
import os
from pathlib import Path
import stat
import tempfile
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


def aggregate(data, now):
    """Build one matched cohort without exporting per-case identifiers."""
    observed = number(data['observedAt'])
    require(0 <= now - observed < 300)
    scope = {}
    for field in ('tenant', 'repository', 'cohort', 'model', 'currency'):
        value = data[field]
        require(isinstance(value, str) and 0 < len(value) <= 128 and value.isprintable() and value == value.strip())
        scope[field] = value
    report = dict(observedAt=observed, tenantViolations=number(data['tenantViolations']),
                  newConfirmedHighRiskMisses=number(data['newConfirmedHighRiskMisses']))
    cases = None
    for name in ('full', 'incremental'):
        rows = data[name]
        require(isinstance(rows, list) and 0 < len(rows) <= 10000)
        keys, latencies = set(), []
        cost = parsed = fallback = 0
        for row in rows:
            key = row['caseId']
            require(isinstance(key, str) and 0 < len(key) <= 128 and key.strip() == key and key not in keys)
            keys.add(key)
            require(all(row[field] == value for field, value in scope.items()))
            require(type(row['parsed']) is bool and type(row['fallback']) is bool)
            parsed += row['parsed']
            fallback += row['fallback']
            cost += number(row['costMicros'])
            latency = number(row['latencyMs'])
            require(latency > 0)
            latencies.append(latency)
        require(cases is None or keys == cases)
        cases = keys
        report[name] = dict(**scope, samples=len(keys), parsed=parsed, fallback=fallback,
                            costMicros=number(cost), p95Ms=sorted(latencies)[(95 * len(keys) - 1) // 100])
    return report


def metrics(report, now):
    decision = reason(report, now)

    def rates(arm):
        count = arm['samples']
        return dict(parsedPercent=round(100 * arm['parsed'] / count, 2),
                    fallbackPercent=round(100 * arm['fallback'] / count, 2),
                    meanCostMicros=round(arm['costMicros'] / count, 2))

    return dict(**report, decision=decision, manualReviewCandidate=decision == 'healthy',
                rates={name: rates(report[name]) for name in ('full', 'incremental')},
                savedMicros=report['full']['costMicros'] - report['incremental']['costMicros'])


def publish(path, report):
    require(path.name.endswith('.json') and not path.is_symlink())
    encoded = json.dumps(report, separators=(',', ':')).encode()
    require(len(encoded) <= 16384)
    stream = tempfile.NamedTemporaryFile(dir=path.parent, delete=False)
    temp = Path(stream.name)
    try:
        with stream:
            stream.write(encoded)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def generate(source, destination, now):
    limit = 8 * 1024 * 1024
    require(source.resolve() != destination.resolve() and stat.S_ISREG(source.lstat().st_mode))
    with source.open('rb') as stream:
        raw = stream.read(limit + 1)
    require(len(raw) <= limit)
    report = metrics(aggregate(json.loads(raw, object_pairs_hook=unique), now), now)
    publish(destination, report)
    return report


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
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument('--enforce', action='store_true')
    modes.add_argument('--aggregate-to', type=Path, help='Aggregate paired observations to a JSON report only')
    args = parser.parse_args()
    if args.aggregate_to is not None:
        try:
            result = generate(args.report, args.aggregate_to, int(time.time()))
        except (OSError, TypeError, ValueError, KeyError, RecursionError):
            print(json.dumps(dict(decision='invalid_or_stale', action='no_write')))
            raise SystemExit(2)
        print(json.dumps(result))
        raise SystemExit(0 if result['decision'] in ('healthy', 'warming') else 2)
    decision = evaluate(args.report, int(time.time()))
    action = enforce(Path('/run/repoguard'), decision) if args.enforce else 'dry_run'
    print(json.dumps(dict(decision=decision, action=action)))
    raise SystemExit(2 if action == 'dry_run' and decision not in ('healthy', 'warming') else 0)
