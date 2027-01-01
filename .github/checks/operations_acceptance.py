"""Read-only post-release assessment. No network unless --verify is explicitly requested."""
import argparse
import json
import math
from pathlib import Path
import re
import runpy
import subprocess
import time

HERE = Path(__file__).resolve().parent
preflight = runpy.run_path(str(HERE / 'operations_preflight.py'))
SERVICES = runpy.run_path(str(HERE / 'release_acceptance.py'))['SERVICES']
HOST = preflight['SERVICES']
FAILURES = {key + 'FailurePercent' for key in (*HOST, 'review')}
METRICS = FAILURES | {'edgeP95Ms', 'reviewP95Ms', 'minRamFreeMiB', 'peakCpuPercent'}
EXIT = {'READY': 0, 'WARNING': 1, 'BLOCKED': 2, 'INSUFFICIENT_EVIDENCE': 3}


def require(value):
    if not value:
        raise ValueError('inconsistent evidence')


def warnings(row, hours):
    samples = row['samples']
    require(isinstance(samples, list) and len(samples) == 2
            and all(type(n) is int and 20 <= n <= 10000 for n in samples))
    require(set(row['metrics']) == METRICS)
    precise = row.get('precision', 1)
    require(type(precise) is int and precise in (1, 2))
    alerts = []
    ambiguous = False
    for name in sorted(METRICS):
        metric = row['metrics'][name]
        left, right, delta = (metric[k] for k in ('before', 'after', 'delta'))
        maximum = 100 if name.endswith('Percent') else 86400000 if name == 'reviewP95Ms' else 10**12
        require(all(type(n) in (int, float) and math.isfinite(n) for n in (left, right, delta))
                and 0 <= left <= maximum and 0 <= right <= maximum
                and abs(right - left - delta) <= (0 if precise == 2 else .00101))
        if name in FAILURES:
            review = name == 'reviewFailurePercent'
            a, b = samples if review else (hours * 12, hours * 12)
            # Legacy rates round to 0.001 percentage points. At most 10,000 samples
            # means consecutive failure counts differ by at least 0.01 points.
            counts = metric['failed'] if precise == 2 else [round(left*a/100), round(right*b/100)]
            require(isinstance(counts, list) and len(counts) == 2 and all(type(n) is int for n in counts))
            x, y = counts
            require(0 <= x <= a and 0 <= y <= b and (not review or min(a-x, b-y) >= 20))
            tolerance = 0 if precise == 2 else .000501
            require(abs(100*x/a - left) <= tolerance and abs(100*y/b - right) <= tolerance)
            worse = y*a > x*b
        elif name == 'peakCpuPercent':
            ambiguous = precise == 1 and abs(delta - 10) <= .000501
            worse = delta >= 10
        else:
            require(type(left) is int and type(right) is int and delta == right - left)
            worse = (delta < 0 and -5*delta >= left if name == 'minRamFreeMiB'
                     else delta > 0 and 5*delta >= left)
        if worse:
            alerts.append(name)
    if ambiguous:
        return None
    require(sorted(row['warnings']) == alerts)
    require(row['decision'] == ('REVIEW_ROLLBACK' if alerts else 'NO_REGRESSION'))
    return alerts


def evaluate(host, evidence, manifest, quality, now, verified):
    blocked, missing, alerts = [], [], []
    if any(item.get('simulation') is not None for item in (host, evidence, manifest)):
        missing.append('simulation')
    if verified is False:
        blocked.append('signature')
    elif verified is not True:
        missing.append('signature')
    try:
        reasons = preflight['assess'](host, evidence, manifest, now)
        for reason in reasons:
            (missing if reason.startswith('stale_') else blocked).append(reason)
        day = host['yesterday']
        require(all(type(day[k]) is int for k in ('expected', 'sampled', 'missing')))
        require(all(type(day['checks'][s][k]) is int for s in HOST for k in ('ok', 'failed', 'unknown')))
        require(type(evidence['runId']) is int and type(evidence['rehearsedSchema']) is int)
    except KeyError:
        missing.append('preflight')
    except (TypeError, ValueError, AttributeError):
        blocked.append('invalid_preflight')
    sha = manifest['gitSha']
    for service in SERVICES:
        value = evidence.get('services', {}).get(service)
        if value is None:
            missing.append(service)
        elif value != 'healthy ' + sha:
            blocked.append(service)
    if quality.get('current') is None or quality.get('simulation') is not None:
        missing.append('observation_identity')
    elif quality['current'] != sha:
        blocked.append('observation_revision')
    slot, cut = quality.get('observedSlot'), quality.get('cutover')
    if type(slot) is not int or not 0 <= now // 300 - slot < 3:
        missing.append('observation_age')
    previous = None
    for hours in (1, 6, 24):
        key = f'window_{hours}h'
        row = quality.get('reports', {}).get(str(hours))
        if (not row or row.get('decision') == 'INSUFFICIENT_EVIDENCE' or row.get('simulation') is not None
                or type(cut) is not int or type(slot) is not int or slot <= cut + hours * 12):
            missing.append(key)
            continue
        try:
            require(type(row['hours']) is int and row['hours'] == hours and type(row['cutoverSlot']) is int
                    and row['cutoverSlot'] == cut and all(type(v) is int for v in row['startSlots'])
                    and cut >= hours * 12 and row['startSlots'] == [cut - hours * 12, cut + 1])
            require(row['after'] == sha and re.fullmatch('[a-f0-9]{40}', row['before'])
                    and row['before'] != sha and previous in (None, row['before']))
            previous = row['before']
            changes = warnings(row, hours)
            if changes is None:
                missing.append(key + '_precision')
            else:
                alerts.extend(key + '_' + name for name in changes)
        except KeyError:
            missing.append(key)
        except (TypeError, ValueError, AttributeError, OverflowError):
            blocked.append(key + '_inconsistent')
    result = ('BLOCKED' if blocked else 'INSUFFICIENT_EVIDENCE' if missing else 'WARNING' if alerts else 'READY')
    return dict(result=result, blocked=blocked, missing=missing, warnings=alerts)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('host', 'evidence', 'manifest', 'quality'):
        parser.add_argument(name, type=Path)
    parser.add_argument('--verify', action='store_true')
    args = parser.parse_args()
    try:
        manifest = preflight['load'](args.manifest)
        preflight['release']['validate'](manifest)
        verified = None
        if args.verify:
            if manifest['source']['repository'] != 'cocojiu/PRAgent' or manifest['source']['ref'] != 'refs/heads/main':
                raise ValueError('release identity')
            verified = preflight['signature'](args.manifest, manifest) and preflight['load'](args.manifest) == manifest
        result = evaluate(preflight['load'](args.host), preflight['load'](args.evidence), manifest,
                          preflight['load'](args.quality), int(time.time()), verified)
    except (OSError, subprocess.TimeoutExpired, KeyError):
        result = dict(result='INSUFFICIENT_EVIDENCE', missing=['input_or_verifier'])
    except (ValueError, TypeError, AttributeError, OverflowError, RecursionError, subprocess.SubprocessError):
        result = dict(result='BLOCKED', blocked=['invalid_input_or_signature'])
    print(json.dumps(result))
    return EXIT[result['result']]


if __name__ == '__main__':
    raise SystemExit(main())
