"""Collect only aggregate counters on the host. Verify the public edge on the runner."""
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path
from urllib.request import build_opener, HTTPRedirectHandler

SERVICES = ('repoguard-backend', 'repoguard-backend-worker', 'repoguard-frontend')


def snapshot(after):
    memory = Path('/proc/meminfo').read_text().splitlines()
    free = next(int(line.split()[1]) for line in memory if line.startswith('MemAvailable:'))
    result = dict(memory=free // 1024, disk=shutil.disk_usage('.').free // 1048576)
    if after:
        template = '{{.State.Health.Status}} {{index .Config.Labels "org.opencontainers.image.revision"}}'
        result['services'] = {
            name: subprocess.check_output(['docker', 'inspect', '--format', template, name],
                                          text=True, timeout=10).strip() for name in SERVICES
        }
    return result


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def public_check(path):
    url = 'https://pragent.top' + path
    with build_opener(NoRedirect).open(url, timeout=10) as response:
        if response.status != 200:
            return False
        if path == '/':
            return bool(response.read(256))
        return json.loads(response.read(8192)).get('status') == 'UP'


def verify(before, after, manifest, probe):
    revision = manifest['gitSha']
    schema = manifest['schema']['requiredVersion']
    if not re.fullmatch('[a-f0-9]{40}', revision) or type(schema) is not int or schema < 1:
        raise ValueError('Invalid target')
    print('### Production verification')
    print(f'Approved commit `{revision}`, database minimum V{schema} and backup checks passed.')
    for key in ('disk', 'memory'):
        start, end = before[key], after[key]
        if any(type(v) is not int or v < 0 for v in (start, end)):
            raise ValueError('Missing capacity')
        print(f'- Available {key} (MiB) {start} → {end} ({end-start:+})')
    failed = []
    for name in SERVICES:
        if after['services'].get(name) != 'healthy ' + revision:
            failed.append(name)
    for path in ('/actuator/health/liveness', '/actuator/health/readiness', '/'):
        try:
            if not probe(path):
                failed.append(path)
        except (OSError, ValueError, AttributeError):
            failed.append(path)
    if failed:
        print('Failed checks after cutover (no automatic rollback here): ' + ', '.join(failed))
        return False
    print('API, Worker, frontend, public liveness, readiness and home passed.')
    return True


if __name__ == '__main__':
    if sys.argv[1] in ('before', 'after'):
        print(json.dumps(snapshot(sys.argv[1] == 'after')))
    else:
        before, after, manifest = [json.loads(Path(file).read_bytes()) for file in sys.argv[1:]]
        sys.exit(0 if verify(before, after, manifest, public_check) else 1)
