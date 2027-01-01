#!/usr/bin/env python3
"""Five-minute host-local availability samples. No external clients or credentials."""
import argparse
from collections import Counter
from datetime import datetime, timedelta, timezone
import fcntl
import http.client
import json
import math
import os
from pathlib import Path
import re
import shutil
from statistics import median
import subprocess
import sys
import tempfile
import time

ZONE = timezone(timedelta(hours=8))
INTERVAL = 300
SERVICES = ('backend', 'backend-worker', 'mysql', 'rabbitmq')
CHECKS = SERVICES + ('edge',)
UNKNOWN_REASONS = ('starting', 'no_healthcheck', 'inspect_timeout', 'inspect_error', 'unrecognized')


def deployment_active(root):
    # Observe the deployment flock without taking a lock that could block a deployment.
    try:
        info = (root / '.deploy.lock').lstat()
        target = (os.major(info.st_dev), os.minor(info.st_dev), info.st_ino)
        for line in Path('/proc/locks').read_text().splitlines():
            fields = line.split()
            if fields[1] == 'FLOCK' and fields[3] == 'WRITE':
                major, minor, inode = fields[5].split(':')
                if (int(major, 16), int(minor, 16), int(inode)) == target:
                    return True
        return False
    except (OSError, ValueError, IndexError):
        return None


def probe_container(service, lifecycle=None, diagnostics=None):
    try:
        status = subprocess.check_output(
            ['docker', 'inspect', '--type', 'container', '--format',
             '{{if .State.Running}}{{if .State.Health}}{{.State.Health.Status}}{{else}}no_healthcheck{{end}}{{else}}stopped{{end}}'
             '|{{.State.StartedAt}}|{{.Image}}|{{.State.OOMKilled}}|{{.State.ExitCode}}|{{.RestartCount}}'
             '|{{if .State.Health}}{{.State.Health.FailingStreak}}{{else}}0{{end}}',
             'repoguard-' + service], stderr=subprocess.DEVNULL, timeout=5, text=True).strip()
    except subprocess.TimeoutExpired:
        return None, 'inspect_timeout'
    except (OSError, subprocess.SubprocessError):
        return None, 'inspect_error'
    status, *details = status.split('|')
    if len(details) == 6:
        started, image, oom, code, restarts, streak = details
        details = [started, image]
        if diagnostics is not None and oom in ('true', 'false') and all(
                re.fullmatch(r'[0-9]{1,10}', n) for n in (code, restarts, streak)):
            reason = status if status in ('healthy', 'unhealthy', 'stopped', 'starting', 'no_healthcheck') else 'unrecognized'
            diagnostics[service] = dict(oom=oom == 'true', exitCode=int(code), restarts=int(restarts),
                                        failures=int(streak), state=reason)
    if lifecycle is not None and len(details) == 2:
        started, image = details
        if re.fullmatch(r'[2-9][0-9]{3}-[0-9-]{5}T[0-9:]{8}(?:[.][0-9]{1,9})?Z', started) and re.fullmatch(
                'sha256:[0-9a-f]{64}', image):
            lifecycle[service] = [started, image[7:23]]
    if status in ('healthy', 'unhealthy', 'stopped'):
        return status == 'healthy', None
    return None, status if status in ('starting', 'no_healthcheck') else 'unrecognized'


def check_counts(rows, key):
    reasons = Counter()
    for row in rows:
        if row[key] is None:
            code = row.get('unknownReasons', {}).get(key)
            reasons[code if code in UNKNOWN_REASONS else 'unspecified'] += 1
    counts = dict(ok=sum(r[key] is True for r in rows), failed=sum(r[key] is False for r in rows),
                  unknown=sum(reasons.values()))
    if reasons:
        counts['unknownReasons'] = dict(reasons)
    return counts


def collect(root):
    def cpu():
        fields = list(map(int, Path('/proc/stat').read_text().splitlines()[0].split()[1:9]))
        return sum(fields), fields[3] + fields[4]

    first, idle = cpu()
    time.sleep(1)
    last, end_idle = cpu()
    memory = {key: int(value.split()[0]) for key, value in
              (line.split(':', 1) for line in Path('/proc/meminfo').read_text().splitlines())
              if key in ('MemTotal', 'MemAvailable')}
    usage = shutil.disk_usage(root)
    sample = dict(cpuPercent=round(100 * (1 - (end_idle - idle) / (last - first)), 1) if last > first else None,
                  ramFreeMiB=memory['MemAvailable'] // 1024, ramTotalMiB=memory['MemTotal'] // 1024,
                  diskFreeMiB=usage.free // 1048576, diskTotalMiB=usage.total // 1048576)
    sample.update(deploymentLock=deployment_active(root), diagnostics={}, lifecycle={})
    for service in SERVICES:
        sample[service], reason = probe_container(service, sample['lifecycle'], sample['diagnostics'])
        if reason:
            sample.setdefault('unknownReasons', {})[service] = reason
    start = time.monotonic()
    connection = http.client.HTTPConnection('127.0.0.1', 80, timeout=5)
    try:
        connection.request('GET', '/healthz')
        response = connection.getresponse()
        sample['edge'] = response.status == 200 and response.read(64).strip() == b'ok'
    except (OSError, http.client.HTTPException):
        sample['edge'] = False
    finally:
        connection.close()
    sample['edgeMs'] = round((time.monotonic() - start) * 1000)
    return sample


def advance(state, now, sample):
    slot = now // INTERVAL
    last = state.get('slot', -1)
    if slot <= last:
        return state
    previous = state.get('streak', {}) if slot == last + 1 else {}
    streak, alarms = {}, set(state.get('alarms', []))
    for key in CHECKS:
        for name, failed in ((key, sample[key] is False), ('unknown_' + key, sample[key] is None)):
            streak[name] = previous.get(name, 0) + 1 if failed else 0
            if streak[name] >= 3:
                alarms.add(name)
            if sample[key] is True or (name.startswith('unknown_') and sample[key] is not None):
                alarms.discard(name)
    return dict(slot=slot, sampled=now, streak=streak, alarms=sorted(alarms),
                rows=[r for r in state.get('rows', []) if r['slot'] > slot - 576] +
                     [dict(sample, slot=slot)])


def report(state, day, now):
    start = int(datetime.strptime(day, '%Y-%m-%d').replace(tzinfo=ZONE).timestamp()) // INTERVAL
    end = min(start + 288, now // INTERVAL + 1)
    return dict(date=day, **summarize(state, start, end))


def summarize(state, start, end):
    if not 0 < end - start <= 288:
        raise ValueError('invalid_report_window')
    rows = [r for r in state['rows'] if start <= r['slot'] < end]
    latency = sorted(r['edgeMs'] for r in rows)
    return dict(expected=end - start, sampled=len(rows), missing=end - start - len(rows),
                checks={key: check_counts(rows, key) for key in CHECKS},
                peakCpuPercent=max((r['cpuPercent'] for r in rows if r['cpuPercent'] is not None), default=None),
                minRamFreeMiB=min((r['ramFreeMiB'] for r in rows), default=None),
                minDiskFreeMiB=min((r['diskFreeMiB'] for r in rows), default=None),
                edgeP95Ms=latency[math.ceil(.95 * len(latency)) - 1] if latency else None)


def correlate(event, row, key):
    flags = event['signals']
    diagnosis = row.get('diagnostics', {}).get(key, {})
    reason = row.get('unknownReasons', {}).get(key) or diagnosis.get('state')
    if reason in UNKNOWN_REASONS + ('unhealthy', 'stopped') and reason not in flags:
        flags.append(reason)
    for signal, hit in [('oom_killed', diagnosis.get('oom') is True),
                        ('cpu_high', (row.get('cpuPercent') or 0) >= 85),
                        ('memory_low', row['ramFreeMiB'] < 512), ('disk_low', row['diskFreeMiB'] < 5120)]:
        if hit and signal not in flags:
            flags.append(signal)
    if row.get('deploymentLock') is True:
        event['context'] = 'maintenance_lock'
    elif row.get('deploymentLock') is None and event['context'] != 'maintenance_lock':
        event['context'] = 'unknown'
    if diagnosis:
        event['restartCount'] = diagnosis['restarts']
        event['maxHealthFailures'] = max(event.get('maxHealthFailures', 0), diagnosis['failures'])
        if diagnosis['state'] == 'stopped':
            event['exitCode'] = diagnosis['exitCode']


def timeline(rows, end):
    events = []
    for key in CHECKS:
        current = None
        for slot in range(end - 288, end):
            row = rows.get(slot)
            if row is None:
                current = None
                continue
            if row[key] is not True:
                if not current:
                    current = dict(service=key, start=slot, failed=0, unknown=0,
                                   recovery=None, restarted=False, imageChanged=False,
                                   signals=[], context="no_lock_observed")
                    events.append(current)
                current['failed' if row[key] is False else 'unknown'] += 1
            if current:
                correlate(current, row, key)
                before = rows.get(slot - 1, {}).get('lifecycle', {}).get(key)
                after = row.get('lifecycle', {}).get(key)
                if before and after:
                    current['restarted'] |= before[0] != after[0]
                    current['imageChanged'] |= before[1] != after[1]
                if row[key] is True:
                    current['recovery'] = slot
                    current = None
    events.sort(key=lambda event: event['start'], reverse=True)
    return dict(events=events[:24], omitted=max(0, len(events) - 24))


def rolling(state, now):
    end = now // INTERVAL + 1
    windows = []
    for hours in (1, 6, 24):
        start = end - hours * 12
        windows.append(dict(hours=hours, startSlot=start, **summarize(state, start, end)))
    rows = {r['slot']: r for r in state['rows']}
    points = []
    for slot in range(end - 288, end):
        row = rows.get(slot)
        points.append([row['cpuPercent'], row['ramFreeMiB'], row['diskFreeMiB']] if row else None)
    days = None if is_stale(state, now) else disk_days(points)
    return dict(windows=windows, resources=points, diskDays=days, timeline=timeline(rows, end))


def is_stale(state, now):
    return not 0 <= now - state['sampled'] < 3 * INTERVAL


def disk_days(points):
    # Match resourceTrend.ts, including rounding positive half-tenths up.
    if len(points) != 288 or None in points:
        return None
    hourly = [median(p[2] for p in points[i:i + 12]) for i in range(0, 288, 12)]
    rates = [(hourly[i] - hourly[j]) / (j - i) for i in range(24) for j in range(i + 1, 24)]
    if hourly[-1] >= hourly[0] or sum(rate > 0 for rate in rates) * 4 < 3 * len(rates):
        return None
    return math.floor(hourly[-1] * 10 / (24 * median(rates)) + 0.5) / 10


def publish(path, data):
    stream = tempfile.NamedTemporaryFile(dir=path.parent, mode='w', delete=False)
    try:
        with stream:
            json.dump(data, stream, separators=(',', ':'))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(stream.name, path)
    finally:
        Path(stream.name).unlink(missing_ok=True)


def check_day(data, requested):
    previous = data['yesterday']
    date = datetime.strptime(requested, '%Y-%m-%d').date()
    if requested != str(date) or previous['date'] != requested or data['today']['date'] != str(date + timedelta(days=1)):
        raise ValueError('unexpected_report_date')
    if data['stale'] is not False or previous['expected'] != 288 or previous['sampled'] != 288 or previous['missing'] != 0:
        raise ValueError('incomplete_daily_coverage')
    for key in CHECKS:
        check = previous['checks'][key]
        counts = [check[field] for field in ('ok', 'failed', 'unknown')]
        if any(type(n) is not int or n < 0 for n in counts) or sum(counts) != 288:
            raise ValueError('invalid_daily_counts')
    return previous


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('mode', choices=['sample', 'status', 'check-day'])
    parser.add_argument('--root', type=Path, default=Path('/opt/repoguard'))
    parser.add_argument('--date')
    args = parser.parse_args()
    if args.mode == 'check-day':
        if not args.date:
            parser.error('check-day requires --date')
        previous = check_day(json.load(sys.stdin), args.date)
        print(f"coverage_date={args.date} sampled=288 missing=0")
        for key in CHECKS:
            check = previous['checks'][key]
            print(f"{key} failed={check['failed']} unknown={check['unknown']}")
        return 0
    if args.date is not None:
        parser.error('--date requires check-day')
    directory = args.root / '.deploy-state'
    for folder in (args.root, directory):
        if folder.resolve(strict=True) != folder or folder.stat().st_uid != os.geteuid() or folder.stat().st_mode & 0o022:
            raise RuntimeError('unsafe_state_directory')
    path = directory / 'host-observation.json'
    writing = args.mode == 'sample'
    flags = (os.O_RDWR | os.O_CREAT) if writing else os.O_RDONLY
    try:
        descriptor = os.open(directory / 'host-observation.lock', flags | os.O_NOFOLLOW, 0o600)
    except FileNotFoundError:
        if writing:
            raise
        print('host_observation=NO_DATA')
        return 2
    with os.fdopen(descriptor, 'r+' if writing else 'r') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX if writing else fcntl.LOCK_SH)
        now = int(time.time())
        if path.is_symlink() or (path.exists() and path.stat().st_size > 1048576):
            raise RuntimeError('unsafe_state')
        state = json.loads(path.read_bytes()) if path.exists() else {}
        if args.mode == 'sample' and now // INTERVAL > state.get('slot', -1):
            state = advance(state, now, collect(args.root))
            publish(path, state)
        today = datetime.fromtimestamp(now, ZONE).date()
        if not state:
            print('host_observation=NO_DATA')
            return 2
        current = report(state, str(today), now)
        if args.mode == 'sample':
            publish(directory / 'host-observation-yesterday.json', report(state, str(today - timedelta(days=1)), now))
        stale = is_stale(state, now)
        result = dict(stale=stale, alarms=state['alarms'], today=current, latest=state['rows'][-1])
        if not writing:
            result.update(rolling(state, now))
            result['yesterday'] = report(state, str(today - timedelta(days=1)), now)
        print(json.dumps(result, separators=(',', ':')))
        return 2 if stale or state['alarms'] else 0


if __name__ == '__main__':
    raise SystemExit(main())
