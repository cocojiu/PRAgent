"""Read-only planning. Only --verify contacts GitHub for attestation verification."""
import argparse
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import runpy
import subprocess
import time

release = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'scripts/release-manifest.py'))
SERVICES = ('backend', 'backend-worker', 'mysql', 'rabbitmq', 'edge')


def assess(host, evidence, manifest, now):
    reasons = []
    today = datetime.fromtimestamp(now, timezone(timedelta(hours=8))).date()
    latest = host['latest']
    slot = latest['slot']
    if (host['stale'] is not False or type(slot) is not int or not 0 <= now // 300 - slot < 3
            or host['today']['date'] != str(today)):
        reasons.append('stale_host')
    if host['alarms'] != [] or any(latest[key] is not True for key in SERVICES):
        reasons.append('unhealthy_service')
    day = host['yesterday']
    if (day['date'] != str(today - timedelta(days=1)) or day['expected'] != 288
            or day['sampled'] != 288 or day['missing'] != 0):
        reasons.append('coverage')
    for key in SERVICES:
        counts = day['checks'][key]
        if [counts[k] for k in ('ok', 'failed', 'unknown')] != [288, 0, 0]:
            reasons.append('history_' + key)
    if type(evidence['observedAt']) is not int or not 0 <= now - evidence['observedAt'] < 900:
        reasons.append('stale_evidence')
    if evidence['backup'] != 'READY' or evidence['restoreVerified'] is not True:
        reasons.append('backup')
    if evidence['dockerReady'] is not True:
        reasons.append('docker')
    for obj, key, minimum in [(latest, 'ramFreeMiB', 512), (latest, 'diskFreeMiB', 8192),
                              (evidence, 'minimumAvailableBytes', 8 * 1024**3)]:
        if type(obj[key]) is not int or obj[key] < minimum:
            reasons.append(key)
    release['validate'](manifest)
    source = manifest['source']
    if (source['repository'] != 'cocojiu/PRAgent' or source['ref'] != 'refs/heads/main'
            or source['runId'] != evidence['runId'] or manifest['gitSha'] != evidence['mainSha']
            or manifest['version'] != evidence['version']):
        reasons.append('release_identity')
    if not (type(evidence['schema']) is int and evidence['schema'] == evidence['rehearsedSchema']
            == manifest['schema']['requiredVersion']):
        reasons.append('schema_requires_review')
    return reasons


def signature(path, manifest):
    source = manifest['source']
    repo = source['repository']
    output = subprocess.check_output([
        'gh', 'attestation', 'verify', str(path), '--repo', repo, '--signer-workflow',
        repo + '/' + release['WORKFLOW'], '--source-digest', manifest['gitSha'],
        '--source-ref', source['ref'], '--deny-self-hosted-runners', '--format', 'json'
    ], timeout=60, stderr=subprocess.DEVNULL)
    expected = f"https://github.com/{repo}/actions/runs/{source['runId']}/attempts/{source['runAttempt']}"
    return any(item['verificationResult']['statement']['predicate']['runDetails']['metadata']['invocationId']
               == expected for item in json.loads(output))


def load(path):
    with path.open('rb') as stream:
        data = stream.read(1048577)
    if len(data) > 1048576:
        raise ValueError('oversize')
    return json.loads(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('host', 'evidence', 'manifest'):
        parser.add_argument(name, type=Path)
    parser.add_argument('--verify', action='store_true')
    args = parser.parse_args()
    try:
        manifest = load(args.manifest)
        reasons = assess(load(args.host), load(args.evidence), manifest, int(time.time()))
        if args.verify and not reasons:
            if not signature(args.manifest, manifest) or load(args.manifest) != manifest:
                reasons.append('signature')
    except (OSError, ValueError, KeyError, AttributeError, TypeError, RecursionError, subprocess.SubprocessError):
        reasons = ['invalid_evidence_or_verification_failed']
    print(json.dumps(dict(result='BLOCKED' if reasons else 'READY' if args.verify else 'SIMULATION_ONLY',
                          reasons=reasons)))
    return 2 if reasons else 0


if __name__ == '__main__':
    raise SystemExit(main())
