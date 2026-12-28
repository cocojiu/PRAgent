#!/usr/bin/env python3
"""Read-only planning with local backup copies or a redacted offsite inventory."""
import argparse
from decimal import Decimal, ROUND_CEILING, localcontext
import json
from pathlib import Path
import re
import runpy
import sys

SECRET_ONLY = {'DEPLOY_SSH_KEY', 'DEPLOY_KNOWN_HOSTS', 'REPOGUARD_BACKUP_ENCRYPTION_PASSWORD'}
SETTINGS = {'DEPLOY_HOST', 'DEPLOY_USER', 'DEPLOY_PATH', 'REPOGUARD_BACKUP_ROLE_ARN'} | {
    'REPOGUARD_BACKUP_' + prefix + suffix for prefix in ('', 'REPLICA_')
    for suffix in ('REGION', 'BUCKET', 'KMS_KEY_ID')
}
CONFIRMATIONS = {'independentTargets': 'targets_not_confirmed', 'kmsRegionsMatch': 'kms_region_not_confirmed',
                 'complianceLock': 'lock_not_confirmed'}
FIELDS = {'secrets', 'variables', 'lockDays', 'retentionDays', 'fullBytes', 'binlogBytes',
          'primaryRate', 'replicaRate', 'monthlyLimit', 'currency'} | set(CONFIRMATIONS)


def names(items):
    if not isinstance(items, list) or not all(
            isinstance(key, str) and re.fullmatch('[A-Z][A-Z0-9_]{0,127}', key) for key in items):
        raise ValueError('expected_setting_names')
    return set(items)


def money(value):
    if not isinstance(value, str) or not re.fullmatch(r'[0-9]{1,12}(?:\.[0-9]{1,9})?', value):
        raise ValueError('invalid_price')
    return Decimal(value)


def offsite(config):
    if not isinstance(config, dict) or set(config) != FIELDS:
        raise ValueError('invalid_fields')
    secrets = names(config['secrets'])
    configured = secrets | names(config['variables'])
    missing = sorted((SECRET_ONLY - secrets) | (SETTINGS - configured))
    blockers = ['missing_settings'] if missing else []
    for key, reason in CONFIRMATIONS.items():
        if type(config[key]) is not bool:
            raise ValueError('invalid_confirmation')
        if not config[key]:
            blockers.append(reason)
    lock, retention = config['lockDays'], config['retentionDays']
    if type(lock) is not int or type(retention) is not int or not 30 <= lock <= retention <= 3650:
        raise ValueError('invalid_retention')
    if not all(type(config[k]) is int and 0 < config[k] < 2**53 for k in ('fullBytes', 'binlogBytes')):
        raise ValueError('invalid_size')
    if not isinstance(config['currency'], str) or not re.fullmatch('[A-Z]{3}', config['currency']):
        raise ValueError('invalid_currency')
    # One encrypted object per run per destination. No retries, extra versions or existing objects.
    daily = 4 * config['fullBytes'] + 24 * config['binlogBytes']
    with localcontext() as ctx:
        ctx.prec = 64
        rates = money(config['primaryRate']) + money(config['replicaRate'])
        limit = money(config['monthlyLimit'])

        def scenario(growth):
            size = (daily * (100 + growth) + 99) // 100
            cost = (size * retention * rates / 2**30).quantize(Decimal('0.01'), rounding=ROUND_CEILING)
            return dict(growthPercent=growth, twoCopyBytes=2 * size * retention,
                        storageMonthly=str(cost), overBudget=cost > limit)

        baseline = scenario(0)
        scenarios = [scenario(growth) for growth in (10, 25, 50)]
        if baseline['overBudget']:
            blockers.append('storage_over_budget')
        warning = (not baseline['overBudget'] and scenarios[0]['overBudget'])
    return dict(status='BLOCKED' if blockers else 'OFFLINE_ONLY', missing=missing, blockers=blockers,
                dailyUploads=56, lockedBytes=2 * daily * lock, twoCopyBytes=2 * daily * retention,
                storageMonthly=baseline['storageMonthly'], currency=config['currency'],
                growthScenarios=scenarios, budgetWarning=warning,
                excludes=['requests', 'kms', 'transfer', 'retrieval', 'retries', 'existing_versions'])


def history(base):
    if not base.is_absolute() or base.resolve(strict=True) != base:
        raise ValueError('unsafe_root')
    inventory = runpy.run_path(str(Path(__file__).with_name('scheduled-mysql-backup.py')))['inventory_unverified']
    report = inventory(base / 'backups' / 'scheduled-mysql', base / 'backup-operations', verify=True)
    report['status'] = ('CHECKSUM_FAILED' if report['checksumFailures'] else
                        'RESTORE_REQUIRED' if report['unverifiedPairs'] else 'EMPTY')
    return report


def unique_fields(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError('duplicate_field')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    commands.add_parser('history', help='Inspect a static local copy only').add_argument('base', type=Path)
    commands.add_parser('offsite', help='Read redacted JSON from stdin')
    args = parser.parse_args()
    try:
        if args.command == 'history':
            report = history(args.base)
        else:
            raw = sys.stdin.buffer.read(65537)
            if len(raw) > 65536:
                raise ValueError('input_limit')
            report = offsite(json.loads(raw.decode('utf-8-sig'), object_pairs_hook=unique_fields))
    except (OSError, ValueError, RuntimeError, OverflowError):
        report = {'status': 'INVALID_INPUT_OR_INVENTORY'}
    print(json.dumps(report, sort_keys=True))
    return 0 if report['status'] in ('OFFLINE_ONLY', 'EMPTY', 'RESTORE_REQUIRED') else 2


if __name__ == '__main__':
    sys.exit(main())
