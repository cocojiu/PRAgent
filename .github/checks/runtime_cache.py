"""Verify APK execution in separate BuildKit plain-progress builds."""
import argparse
import json
from pathlib import Path
import re
import subprocess


def verify(text, cached):
    # BuildKit can resume a vertex and print the same header after interleaved work.
    steps = set(re.findall(
        r'^(#\d+) (\[[^\]\n]+\] RUN apk upgrade --no-cache(?=[ \t]|$)[^\n]*)$', text, re.M
    ))
    if len(steps) != 1:
        raise ValueError('runtime APK step missing or ambiguous')
    vertex, _ = steps.pop()
    terminal = set(re.findall(
        '^' + re.escape(vertex) + r' (CACHED|DONE|ERROR|CANCELED)(?=[:\s]|$)', text, re.M
    ))
    expected = 'CACHED' if cached else 'DONE'
    evidence = r' CACHED[ \t]*$' if cached else r' DONE(?:\s|$)'
    if terminal != {expected} or not re.search('^' + re.escape(vertex) + evidence, text, re.M):
        raise ValueError('runtime cache policy did not execute as requested')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('component', choices=('backend', 'frontend'))
    component = parser.parse_args().component
    prefix = component + '-runtime-'
    for kind, cached in [('cache', True), ('refresh', False)]:
        verify(Path(prefix + kind + '.log').read_text(encoding='utf-8'), cached)
    image_id = subprocess.check_output(
        ['docker', 'image', 'inspect', '--format', '{{.Id}}', 'repoguard/' + component + ':pr-runtime'],
        text=True, timeout=10
    ).strip()
    Path(prefix + 'cache-verification.json').write_text(json.dumps({
        'state': 'verified', 'runtimeStage': 'runtime', 'baselineCacheHit': True,
        'filteredRuntimeExecuted': True, 'imageId': image_id
    }), encoding='utf-8')


if __name__ == '__main__':
    main()
