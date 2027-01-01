#!/usr/bin/env python3
"""Opt-in local observer. Never changes the active release or publishes alerts."""
import argparse
from datetime import datetime
import fcntl
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time

HERE = Path(__file__).resolve().parent
host = runpy.run_path(str(HERE / 'host-observation.py'))
compare = runpy.run_path(str(HERE / 'compare-release-observations.py'))['compare']
PERIODS = (1, 6, 24)


def revision(sampled):
    template = '{{.State.Running}}|{{.State.StartedAt}}|{{index .Config.Labels "org.opencontainers.image.revision"}}'
    output = subprocess.check_output(['docker', 'inspect', '--type', 'container', '--format', template,
                                      'repoguard-backend', 'repoguard-backend-worker', 'repoguard-frontend'],
                                     text=True, stderr=subprocess.DEVNULL, timeout=10)
    rows = output.splitlines()
    versions = set()
    for line in rows:
        running, started, sha = line.split('|')
        if (running != 'true' or not re.fullmatch('[a-f0-9]{40}', sha)
                or datetime.fromisoformat(started.replace('Z', '+00:00')).timestamp() > sampled):
            return None
        versions.add(sha)
    return versions.pop() if len(rows) == 3 and len(versions) == 1 else None


def reviews(scope, start, end):
    match = re.fullmatch(r'([1-9][0-9]{0,17})/([a-zA-Z0-9_.-]{1,100})/([a-zA-Z0-9_.-]{1,100})', scope)
    if not match or type(start) is not int or type(end) is not int or not 0 < start < end:
        raise ValueError('invalid_scope')
    tenant, owner, repo = match.groups()
    sql = f"""SET time_zone='+08:00';
        START TRANSACTION READ ONLY;
        SELECT /*+ MAX_EXECUTION_TIME(5000) */ id, FLOOR(UNIX_TIMESTAMP(finished_at)/300),
          status IN ('COMPLETED','APPROVED','REJECTED','CHANGES_REQUESTED','PENDING_HUMAN_REVIEW'),
          TIMESTAMPDIFF(MICROSECOND,started_at,finished_at) DIV 1000,
          started_at < FROM_UNIXTIME({start*300})
        FROM review_task WHERE tenant_id={tenant} AND organization='{owner}' AND repository='{repo}'
          AND finished_at >= FROM_UNIXTIME({start*300}) AND finished_at < FROM_UNIXTIME({end*300})
          AND status IN ('COMPLETED','FAILED','EXECUTION_TIMEOUT','APPROVED','REJECTED',
                         'CHANGES_REQUESTED','PENDING_HUMAN_REVIEW')
          AND started_at IS NOT NULL LIMIT 10001;
        COMMIT;"""
    output = subprocess.check_output(['mysql', '--login-path=repoguard-observer', '--batch',
                                      '--skip-column-names', 'repoguard'], input=sql,
                                     text=True, stderr=subprocess.DEVNULL, timeout=15)
    result = []
    for line in output.splitlines():
        key, slot, ok, duration, crossing = line.split('\t')
        if ok not in ('0', '1') or crossing not in ('0', '1') or int(duration) < 0:
            raise ValueError('invalid_status')
        result.append(dict(id=key, slot=int(slot), success=ok == '1', durationMs=int(duration),
                           crossing=crossing == '1'))
    return result


def evaluate(rows, scope, cutover, hours, query):
    size = hours * 12
    groups = []
    tasks = []
    snapshots = []
    for start in (cutover - size, cutover + 1):
        samples = [rows.get(i) for i in range(start, start + size)]
        if not all(samples):
            raise ValueError('missing_samples')
        versions = {row['revision'] for row in samples}
        if len(versions) != 1 or not samples[0]['revision']:
            raise ValueError('mixed_versions')
        summary = host['summarize'](dict(rows=samples), start, start + size)
        snapshots.append(dict(windows=[dict(hours=hours, startSlot=start, **summary)],
                              stale=False, latest=dict(slot=start + size - 1)))
        records = query(scope, start, start + size)
        if len(records) > 10000:
            raise ValueError('sample_limit')
        crossing = [r for r in records if r.get('crossing')]
        local = [r for r in records if not r.get('crossing')]
        tasks.append(dict(completed=len(local), failed=sum(not r['success'] for r in local),
                          crossing=len(crossing), crossingFailed=sum(not r['success'] for r in crossing),
                          crossingMaxMs=max((r['durationMs'] for r in crossing), default=0)))
        groups.append(dict(scope='selected', startSlot=start, revision=samples[0]['revision'], reviews=local))
    try:
        result = compare(*snapshots, dict(hours=hours, cutoverSlot=cutover, before=groups[0], after=groups[1]))
    except ValueError as exc:
        reason = str(exc) if str(exc) in ('invalid_sample_size', 'insufficient_successes') else 'invalid_evidence'
        return dict(hours=hours, decision='INSUFFICIENT_EVIDENCE', reason=reason, tasks=tasks)
    return dict(result, tasks=tasks, decision='REVIEW_ROLLBACK' if result['warnings'] else 'NO_REGRESSION')


def advance(state, sample, sha, scope, query=reviews):
    slot = sample['slot']
    rows = {r['slot']: r for r in state.get('rows', []) if r['slot'] >= slot - 600}
    if rows and max(rows) >= slot:
        raise ValueError('duplicate_or_reversed_slot')
    previous = next((rows[i] for i in sorted(rows, reverse=True) if rows[i]['revision']), None)
    cutover = state.get('cutover')
    reports = dict(state.get('reports', {}))
    history = list(state.get('history', []))
    if previous and sha and previous['revision'] != sha:
        # A single mixed transition sample may be excluded, never fill missing slots.
        boundary = rows.get(slot - 1)
        if cutover is not None:
            history.append(dict(cutover=cutover, reports=reports))
        cutover = slot - 1 if boundary and boundary['revision'] is None else slot
        reports = {}
    rows[slot] = dict(sample, revision=sha)
    if cutover is not None:
        for hours in PERIODS:
            # The final review interval must be closed before querying tasks.
            prior = reports.get(str(hours), {})
            if (prior and (prior.get('reason') != 'query_unavailable' or prior['attempts'] >= 3)
                    or slot <= cutover + hours * 12):
                continue
            try:
                reports[str(hours)] = evaluate(rows, scope, cutover, hours, query)
            except (OSError, subprocess.SubprocessError):
                reports[str(hours)] = dict(hours=hours, decision='INSUFFICIENT_EVIDENCE',
                                           reason='query_unavailable', attempts=prior.get('attempts', 0) + 1)
            except ValueError as exc:
                reason = str(exc) if str(exc) in ('missing_samples', 'mixed_versions', 'sample_limit') else 'invalid_evidence'
                reports[str(hours)] = dict(hours=hours, decision='INSUFFICIENT_EVIDENCE', reason=reason)
    return dict(rows=list(rows.values()), cutover=cutover, reports=reports, scope=scope, history=history[-10:])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('scope', help='tenantId/owner/repository')
    args = parser.parse_args()
    if not re.fullmatch(r'[1-9][0-9]{0,17}/[a-zA-Z0-9_.-]{1,100}/[a-zA-Z0-9_.-]{1,100}', args.scope):
        raise ValueError('invalid_scope')
    directory = Path('/opt/repoguard/.deploy-state')
    if directory.resolve(strict=True) != directory or directory.stat().st_uid != os.geteuid() or directory.stat().st_mode & 0o022:
        raise ValueError('unsafe_directory')
    path = directory / 'release-observer.json'
    source = directory / 'host-observation.json'
    with os.fdopen(os.open(directory / 'release-observer.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600), 'r+') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        for file in (path, source):
            if file.is_symlink() or (file.exists() and file.stat().st_size > 2097152):
                raise ValueError('unsafe_input')
        state = json.loads(path.read_bytes()) if path.exists() else {}
        if state and state['scope'] != args.scope:
            raise ValueError('scope_changed')
        observation = json.loads(source.read_bytes())
        sample = observation['rows'][-1]
        if sample['slot'] != int(time.time()) // 300 or observation['sampled'] // 300 != sample['slot']:
            raise ValueError('stale_sample')
        keys = (*host['CHECKS'], 'slot', 'cpuPercent', 'edgeMs', 'diskFreeMiB', 'ramFreeMiB')
        result = advance(state, {k: sample[k] for k in keys}, revision(observation['sampled']), args.scope)
        host['publish'](path, result)
        print(json.dumps(dict(observedSlot=sample['slot'], cutover=result['cutover'], reports=result['reports'],
                              history=result['history'], current=result['rows'][-1]['revision'])))
        return int(any(row['decision'] != 'NO_REGRESSION' for row in result['reports'].values()))


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (OSError, KeyError, TypeError, ValueError, subprocess.SubprocessError):
        raise SystemExit('observer_input_or_collection_failed')
