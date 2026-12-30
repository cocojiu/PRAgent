#!/usr/bin/env python3
"""Verify Loki source releases and prepare bounded production operations."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile

SOURCE_WORKFLOW = '.github/workflows/production-observability-security.yml'
VERSION = '3.7.8-repoguard.7'
UPSTREAM = '09e6ce2ff1bdc19763a10265b870c86f51c98655'
RUNTIME_CONFIG_SHA = 'fd92c23ef93df13499bc10537ee9561c26af0fd68e43899e1203230a13b4f2a4'
RUNTIME_RULES_SHA = '5583f68f417b20f8d0f5a5e6d7d774ca0f585ea256e7dfbc57ed616108f07e32'
HOST_DISK_COMPOSE_SHA = '9ffb63842b8c3f0c8a13a94ae9a3fc13985b3116391bc26cb8f3c1539a9282f5'
BASELINE_IMAGE = 'grafana/loki:3.7.8@sha256:1107dd5274e0ada47e42472b7a7e71f3b2a2fe878878108f3e2f9e51528f0193'
# Retain the signed .2 release as an explicit legacy baseline. Keep its immutable
# identity explicit so an upgrade never trusts a tag or an arbitrary current image.
PREVIOUS_SECURITY_IMAGE = 'ghcr.io/cocojiu/pragent-loki@sha256:00a2fc9abd6877b0cfd4700231f3e143c798149ddc72efc0f50c7942fa4daeb7'
PREVIOUS_SECURITY_CONFIG = 'sha256:ef460b9668447f4962eb6cfbcf6d3ba23d576d7de378ca5cf81e4d9121550727'
PREVIOUS_SECURITY_VERSION = '3.7.8-repoguard.2'
# The retained .3 production target was independently signed by the protected
# production workflow. Pin its canonical bytes, including its source and target
# mapping, instead of trusting a version label or accepting another registry tag.
RETAINED_SECURITY_TARGET_SHA = '833d3c944edfc420cbc5140c9aa8599f0696a836999ef209b017b328403dfda5'
RETAINED_SECURITY_MANIFEST_SHA = 'aec0fd133cd924d94f201486a271f7cb793ada537aef764cb8cb1b7e2c855a19'
ALLOY_IMAGE = 'grafana/alloy:v1.18.0@sha256:491b0578c04983fd54fe99b587b6fab4404dc46d0dc16677bd6b00cc1140b308'
RUNTIME_RULES = {'RepoGuardApiHeartbeatMissing', 'RepoGuardWorkerHeartbeatMissing',
    'RepoGuardUsageSnapshotStale', 'RepoGuardUncertainUsageAged',
    'RepoGuardBudgetAdmissionDenied', 'RepoGuardQueueWaitHigh',
    'RepoGuardReviewNoConsumers',
    'RepoGuardReviewOldestQueued',
    'RepoGuardReviewStalled',
    'RepoGuardReviewRetryBurst',
    'RepoGuardReviewDeadLetters',
    'RepoGuardReviewEvidenceMissing'}
DIGEST = re.compile(r'sha256:[a-f0-9]{64}\Z')
SHA = re.compile(r'[a-f0-9]{40}\Z')
REPOSITORY = re.compile(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\Z')


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def positive(value):
    return type(value) is int and value > 0


def read_json(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= 1024 * 1024,
        'unsafe_manifest_file')
    return json.loads(path.read_text(encoding='utf-8'))


def write_json(path, value):
    Path(path).write_text(json.dumps(value, sort_keys=True, indent=2) + '\n', encoding='utf-8')


def validate_source(manifest, repository, source_sha, run_id, run_attempt):
    require(REPOSITORY.fullmatch(repository or '') and SHA.fullmatch(source_sha or ''), 'invalid_source_identity')
    require(positive(run_id) and positive(run_attempt), 'invalid_source_run')
    require(isinstance(manifest, dict) and type(manifest.get('formatVersion')) is int
        and manifest['formatVersion'] == 1 and manifest.get('version') == VERSION, 'unsupported_loki_release')
    require(manifest.get('source') == {'repository': repository, 'workflow': SOURCE_WORKFLOW,
        'gitSha': source_sha, 'ref': 'refs/heads/main', 'runId': run_id, 'runAttempt': run_attempt},
        'source_identity_mismatch')
    source = manifest['source']
    require(positive(source['runId']) and positive(source['runAttempt']), 'invalid_manifest_run')
    require(manifest.get('upstreamGitSha') == UPSTREAM, 'unapproved_upstream')
    image = manifest.get('image')
    require(isinstance(image, dict) and image.get('repository') == 'ghcr.io/' + repository.lower() + '-loki'
        and image.get('platform') == 'linux/amd64', 'unexpected_image_target')
    require(all(isinstance(image.get(key), str) and DIGEST.fullmatch(image[key]) for key in ('digest', 'imageId')),
        'invalid_image_digest')
    checks = manifest.get('checks')
    require(checks == {'highCriticalCount': 0, 'configurationValidation': 'passed',
        'persistenceUpgradeRollback': 'passed', 'independentImageTransfer': 'passed',
        'imageProvenance': 'attested', 'sbom': 'attested'} and type(checks['highCriticalCount']) is int,
        'required_checks_missing')
    runtime = manifest.get('runtime')
    require(isinstance(runtime, dict) and runtime.get('configSha256') == RUNTIME_CONFIG_SHA,
        'runtime_configuration_mismatch')
    require(type(runtime.get('memoryLimitBytes')) is int and runtime['memoryLimitBytes'] == 384 * 1024 * 1024
        and type(runtime.get('cpuLimit')) in (int, float) and runtime['cpuLimit'] == 0.5,
        'runtime_resource_gate_missing')
    rules = runtime.get('expectedRules')
    require(isinstance(rules, list) and len(rules) == len(RUNTIME_RULES)
        and all(isinstance(rule, str) for rule in rules) and set(rules) == RUNTIME_RULES, 'runtime_rule_gate_missing')
    require(isinstance(manifest.get('archiveSha256'), str)
        and re.fullmatch('[a-f0-9]{64}', manifest['archiveSha256']), 'invalid_archive_hash')
    evidence = manifest.get('evidenceSha256')
    require(isinstance(evidence, dict) and set(evidence) == {'trivy.json', 'sbom.cdx.json',
        'persistence-result.json', 'transfer-verification.json'}, 'source_evidence_missing')
    require(all(isinstance(value, str) and re.fullmatch('[a-f0-9]{64}', value) for value in evidence.values()),
        'invalid_evidence_hash')
    return manifest


def command(args, timeout=45):
    result = subprocess.run(args, capture_output=True, timeout=timeout)
    require(result.returncode == 0, 'external_command_failed:' + Path(args[0]).name)
    return result.stdout


def github(repository, endpoint):
    return json.loads(command(['gh', 'api', 'repos/' + repository + '/' + endpoint]))


def verify_attestation(subject, path, predicate, repository, sha, invocation):
    raw = command(['gh', 'attestation', 'verify', subject, '--repo', repository,
        '--signer-workflow', repository + '/' + SOURCE_WORKFLOW, '--source-digest', sha,
        '--signer-digest', sha, '--source-ref', 'refs/heads/main', '--deny-self-hosted-runners',
        '--predicate-type', predicate, '--format', 'json'], timeout=90)
    verified = json.loads(raw)
    require(isinstance(verified, list) and verified, 'attestation_missing')
    statements = []
    for item in verified:
        result = item['verificationResult']
        require(invocation in json.dumps(result['signature']['certificate']), 'certificate_run_attempt_mismatch')
        statement = result['statement']
        require(statement['predicateType'] == predicate, 'predicate_type_mismatch')
        if predicate == 'https://slsa.dev/provenance/v1':
            require(statement['predicate']['runDetails']['metadata']['invocationId'] == invocation,
                'provenance_run_attempt_mismatch')
        statements.append(statement)
    Path(path).write_bytes(raw)
    return statements


def fetch_source(args):
    require(REPOSITORY.fullmatch(args.repository or '') and SHA.fullmatch(args.source_sha or ''),
        'invalid_source_identity')
    require(positive(args.run_id), 'invalid_source_run')
    run = github(args.repository, 'actions/runs/' + str(args.run_id))
    require(run['path'] == SOURCE_WORKFLOW and run['head_repository']['full_name'] == args.repository
        and run['event'] == 'workflow_dispatch' and run['head_branch'] == 'main', 'untrusted_source_run')
    require(run['head_sha'] == args.source_sha and run['status'] == 'completed'
        and run['conclusion'] == 'success' and positive(run['run_attempt']), 'source_run_not_successful')
    jobs = github(args.repository, f'actions/runs/{args.run_id}/jobs?filter=latest&per_page=100')['jobs']
    for name in ('Validate immutable observability images', 'Isolated Loki security rebuild',
            'Verify Loki image on a fresh runner', 'Publish checked Loki source image'):
        require(any(job['name'] == name and job['conclusion'] == 'success' for job in jobs), 'source_job_not_successful')
    artifact = f'loki-source-manifest-{args.run_id}-{run["run_attempt"]}'
    artifacts = github(args.repository, f'actions/runs/{args.run_id}/artifacts?per_page=100')['artifacts']
    require(any(item['name'] == artifact and not item['expired'] for item in artifacts), 'source_artifact_missing')
    output = Path(args.output).absolute()
    require(not output.exists() and output.parent.is_dir() and output.parent.resolve() == output.parent,
        'unsafe_output_directory')
    # An isolated directory prevents stale manifests or verification output from being reused.
    with tempfile.TemporaryDirectory(prefix='loki-source-', dir=output.parent) as temporary:
        directory = Path(temporary)
        command(['gh', 'run', 'download', str(args.run_id), '--repo', args.repository,
            '--name', artifact, '--dir', str(directory)], timeout=60)
        path = directory / 'loki-source-manifest.json'
        manifest = validate_source(read_json(path), args.repository, args.source_sha, args.run_id, run['run_attempt'])
        require({item.name for item in directory.iterdir()} == {'loki-source-manifest.json'}, 'unexpected_artifact_contents')
        invocation = f'https://github.com/{args.repository}/actions/runs/{args.run_id}/attempts/{run["run_attempt"]}'
        verify_attestation(str(path), directory / 'source-attestation-verification.json',
            'https://slsa.dev/provenance/v1', args.repository, args.source_sha, invocation)
        image = manifest['image']
        reference = 'oci://' + image['repository'] + '@' + image['digest']
        for kind, predicate in [('provenance', 'https://slsa.dev/provenance/v1'), ('sbom', 'https://cyclonedx.org/bom')]:
            statements = verify_attestation(reference, directory / ('image-' + kind + '-verification.json'),
                predicate, args.repository, args.source_sha, invocation)
            for statement in statements:
                require(any(subject['digest'].get('sha256') == image['digest'].split(':')[1]
                    for subject in statement['subject']), 'signed_image_digest_mismatch')
                if kind == 'sbom':
                    bom = statement['predicate']
                    require(bom['bomFormat'] == 'CycloneDX', 'unsupported_sbom')
                    for name, version in [('stdlib', 'v1.26.12'), ('golang.org/x/net', 'v0.64.0'),
                            ('github.com/go-openapi/swag/yamlutils', 'v0.27.1'),
                            ('github.com/klauspost/compress', 'v1.20.2'),
                            ('github.com/go-jose/go-jose/v4', 'v4.1.6')]:
                        require(any(component['name'] == name and component.get('version') == version
                            for component in bom['components']), 'security_dependency_missing')
        result = {'state': 'verified', 'repository': args.repository, 'gitSha': args.source_sha,
            'runId': args.run_id, 'runAttempt': run['run_attempt'], 'image': image,
            'manifestSha256': hashlib.sha256(path.read_bytes()).hexdigest(),
            'sourceManifestSignatureVerified': True, 'imageProvenanceSignatureVerified': True,
            'imageSbomSignatureVerified': True, 'productionWrites': 0}
        write_json(directory / 'verification-result.json', result)
        # Reserve the destination atomically. Verification is published last;
        # an existing path is never replaced, even if created concurrently.
        output.mkdir(mode=0o700)
        ordered = sorted(directory.iterdir(), key=lambda item: item.name == 'verification-result.json')
        created = []
        try:
            for item in ordered:
                destination = output / item.name
                with destination.open('xb') as target:
                    created.append(destination)
                    target.write(item.read_bytes())
        except BaseException:
            for item in created:
                item.unlink()
            if not any(output.iterdir()):
                output.rmdir()
            raise
    print(json.dumps(result))


class DockerHost:
    """Keep Docker operations behind one bounded, non-shell transport."""
    def inspect(self, name):
        return json.loads(command(['docker', 'inspect', name]))[0]

    def volume(self, name):
        return json.loads(command(['docker', 'volume', 'inspect', name]))[0]

    def compose(self, root, files, *args):
        argv = ['docker', 'compose', '--project-directory', str(root), '-p', 'repoguard-observability',
            '--env-file', str(root / '.env')]
        for path in files:
            argv += ['-f', str(path)]
        environment = os.environ.copy()
        environment['DOCKER_SOCKET_GID'] = str(os.stat('/var/run/docker.sock').st_gid)
        result = subprocess.run([*argv, *args], capture_output=True, env=environment, timeout=30)
        require(result.returncode == 0, 'compose_operation_failed')
        return result.stdout


def reviewed_file(path, root, maximum=1024 * 1024):
    path = Path(path)
    require(path.is_absolute() and path.is_relative_to(root) and path.resolve() == path
        and path.is_file() and not path.is_symlink() and path.stat().st_size <= maximum,
        'unsafe_deployment_file')
    return path


def data_mount(container, target, host):
    mounts = [mount for mount in container['Mounts'] if mount['Destination'] == target]
    require(len(mounts) == 1 and mounts[0]['Type'] == 'volume' and mounts[0]['RW'] is True,
        'unexpected_data_mount')
    mount = mounts[0]
    volume = host.volume(mount['Name'])
    path = Path(volume['Mountpoint'])
    require(volume['Driver'] == 'local' and path.is_absolute() and path.resolve() == path
        and str(path).startswith('/var/lib/docker/volumes/') and path.is_dir()
        and str(path) == mount['Source'], 'unsafe_volume_mountpoint')
    size = int(command(['du', '-sk', '--one-file-system', str(path)]).split()[0]) * 1024
    return {'name': mount['Name'], 'mountpoint': str(path), 'target': target, 'usedBytes': size}


def source_from_args(args):
    path = Path(args.manifest)
    require(isinstance(args.manifest_sha, str) and re.fullmatch('[a-f0-9]{64}', args.manifest_sha),
        'invalid_expected_manifest_hash')
    manifest = read_json(path)
    require(hashlib.sha256(path.read_bytes()).hexdigest() == args.manifest_sha, 'manifest_checksum_mismatch')
    return validate_source(manifest, args.repository, args.source_sha, args.run_id, args.run_attempt)


def validate_running_image(role, reference, manifest, allow_candidate=False, candidate_image=None):
    require(role in ('loki', 'alloy'), 'unexpected_runtime_role')
    allowed = {BASELINE_IMAGE if role == 'loki' else ALLOY_IMAGE}
    if role == 'loki':
        allowed.add(PREVIOUS_SECURITY_IMAGE)
    if role == 'loki' and allow_candidate:
        allowed.add(manifest['image']['repository'] + '@' + manifest['image']['digest'])
        if candidate_image is not None:
            require(isinstance(candidate_image, dict) and set(candidate_image) == {'repository', 'digest', 'imageId', 'runtimeId', 'platform'}
                and candidate_image.get('imageId') == manifest['image']['imageId']
                and candidate_image.get('platform') == 'linux/amd64'
                and isinstance(candidate_image.get('repository'), str)
                and re.fullmatch(r'[a-z0-9][a-z0-9.-]*\.aliyuncs\.com/[a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._-]*', candidate_image.get('repository', ''))
                and all(isinstance(candidate_image.get(key), str) and DIGEST.fullmatch(candidate_image[key]) for key in ('digest', 'runtimeId')),
                'invalid_production_loki_candidate')
            allowed.add(candidate_image['repository'] + '@' + candidate_image['digest'])
    require(reference in allowed, 'unexpected_' + role + '_baseline')


def validate_previous_security_identity(container):
    if container['Config']['Image'] != PREVIOUS_SECURITY_IMAGE:
        return
    # Classic Docker records the config ID; containerd records the pinned
    # platform manifest ID. Both representations must bind this exact release.
    require(container['Image'] in (PREVIOUS_SECURITY_CONFIG, PREVIOUS_SECURITY_IMAGE.split('@')[1]),
        'previous_security_image_identity_changed')
    labels = container['Config'].get('Labels') or {}
    require(labels.get('org.opencontainers.image.revision') == UPSTREAM
        and labels.get('org.opencontainers.image.version') == PREVIOUS_SECURITY_VERSION,
        'previous_security_release_labels_changed')


def active_production_release(container, manifest, root, allow_retained=False):
    files = (container['Config'].get('Labels') or {}).get('com.docker.compose.project.config_files', '').split(',')
    pattern = re.compile(re.escape(str(root)) + r'/\.deploy-state/loki-security-([1-9][0-9]{4,19}-[1-9][0-9]{0,3})/(?:candidate|rollback)\.compose\.json\Z')
    overlays = [(Path(name), pattern.fullmatch(name)) for name in files if pattern.fullmatch(name)]
    require(bool(overlays) and len({path for path, _ in overlays}) == len(overlays),
        'production_loki_target_journal_missing')
    # Compose applies overlays in order and retains earlier release files.
    # The last matching overlay owns the effective Loki release journal.
    overlay, match = overlays[-1]
    reviewed_file(overlay, root)
    path = reviewed_file(overlay.parent / 'result.json', root)
    require(path.stat().st_uid == 0 and stat.S_IMODE(path.stat().st_mode) == 0o600, 'untrusted_loki_target_journal')
    journal = read_json(path)
    target = journal.get('deploymentTarget')
    running_manifest = manifest
    retained = False
    if allow_retained and isinstance(target, dict) and (journal.get('source') != manifest['source']
            or journal.get('candidateImage') != manifest['image']):
        canonical = (json.dumps(target, sort_keys=True, indent=2) + '\n').encode('utf-8')
        require(hashlib.sha256(canonical).hexdigest() == RETAINED_SECURITY_TARGET_SHA
            and journal.get('targetManifestSha256') == RETAINED_SECURITY_TARGET_SHA
            and journal.get('manifestSha256') == RETAINED_SECURITY_MANIFEST_SHA
            and journal.get('state') == 'succeeded', 'untrusted_retained_loki_target')
        labels = container['Config'].get('Labels') or {}
        require(labels.get('org.opencontainers.image.version') == '3.7.8-repoguard.3'
            and labels.get('org.opencontainers.image.revision') == UPSTREAM,
            'retained_loki_release_labels_changed')
        running_manifest = {'source': target['source'], 'image': target['sourceImage']}
        retained = True
    require(type(journal.get('formatVersion')) is int and journal['formatVersion'] == 1
        and journal.get('releaseId') == match.group(1) and journal.get('source') == running_manifest['source']
        and journal.get('candidateImage') == running_manifest['image'] and isinstance(target, dict), 'production_loki_target_source_changed')
    run_id, attempt = (int(item) for item in match.group(1).split('-'))
    approval = target.get('approval') or {}
    require(type(target.get('formatVersion')) is int and target['formatVersion'] == 1 and target.get('source') == running_manifest['source']
        and target.get('sourceImage') == running_manifest['image']
        and target.get('sourceManifestSha256') == journal.get('manifestSha256')
        and isinstance(journal.get('manifestSha256'), str)
        and re.fullmatch('[a-f0-9]{64}', journal.get('manifestSha256', ''))
        and approval.get('environment') == 'production'
        and approval.get('workflow') == '.github/workflows/production-observability-log-stack-upgrade.yml'
        and approval.get('repository') == running_manifest['source']['repository'] and approval.get('ref') == 'refs/heads/main'
        and isinstance(approval.get('gitSha'), str) and SHA.fullmatch(approval['gitSha'])
        and type(approval.get('runId')) is int and approval['runId'] == run_id
        and type(approval.get('runAttempt')) is int and approval['runAttempt'] == attempt,
        'production_loki_target_approval_changed')
    return target.get('image'), running_manifest, retained


def active_production_candidate(container, manifest, root):
    return active_production_release(container, manifest, root)[0]


def production_preflight(manifest, root=Path('/opt/repoguard'), host=None, allow_candidate=False, candidate_image=None):
    """Read current state; do not pull images, create locks, stop services, or copy data."""
    host = host or DockerHost()
    root = Path(root)
    require(root == Path('/opt/repoguard') and root.resolve() == root and root.is_dir(), 'unexpected_deployment_root')
    loki = host.inspect('repoguard-loki')
    alloy = host.inspect('repoguard-alloy')
    containers = {'loki': loki, 'alloy': alloy}
    validate_previous_security_identity(loki)
    known = {BASELINE_IMAGE, PREVIOUS_SECURITY_IMAGE,
        manifest['image']['repository'] + '@' + manifest['image']['digest']}
    running_manifest, retained = manifest, False
    if candidate_image is None and loki['Config']['Image'] not in known:
        candidate_image, running_manifest, retained = active_production_release(loki, manifest, root, allow_retained=True)
        require(allow_candidate or retained, 'unexpected_loki_baseline')
    allow_running = allow_candidate or retained
    for role, expected_user in [('loki', '10001'), ('alloy', '473:473')]:
        container = containers[role]
        labels = container['Config'].get('Labels') or {}
        validate_running_image(role, container['Config']['Image'], running_manifest, allow_running, candidate_image)
        if role == 'loki' and candidate_image is not None and allow_running:
            candidate_reference = candidate_image['repository'] + '@' + candidate_image['digest']
            if container['Config']['Image'] == candidate_reference:
                require(container['Image'] in (running_manifest['image']['imageId'], candidate_image['runtimeId'], candidate_image['digest']),
                    'production_loki_candidate_identity_changed')
        require(container['State']['Status'] == 'running' and not container['State'].get('OOMKilled')
            and container['Config']['User'] == expected_user,
            'unexpected_' + role + '_baseline')
        require(labels.get('com.docker.compose.project') == 'repoguard-observability'
            and labels.get('com.docker.compose.project.working_dir') == str(root), 'unexpected_compose_project')
    require(loki['HostConfig']['Memory'] == manifest['runtime']['memoryLimitBytes'], 'production_memory_limit_changed')
    files = loki['Config']['Labels']['com.docker.compose.project.config_files'].split(',')
    require(1 <= len(files) <= 8 and len(set(files)) == len(files), 'invalid_compose_file_set')
    reviewed = [reviewed_file(name, root) for name in files]
    alloy_files = alloy['Config']['Labels']['com.docker.compose.project.config_files'].split(',')
    if not set(alloy_files) <= set(files):
        # The disk collector is an existing Alloy-only overlay. Preserve its
        # exact reviewed content and order when Loki has not been recreated.
        extra = str(root / 'config/observability/docker-compose.host-disk.yml')
        require(len(files) < 8 and alloy_files == [*files, extra], 'collector_compose_files_not_preserved')
        overlay = reviewed_file(extra, root)
        require(hashlib.sha256(overlay.read_bytes()).hexdigest() == HOST_DISK_COMPOSE_SHA,
            'collector_disk_overlay_changed')
        reviewed.append(overlay)
    config = reviewed_file(root / 'config/observability/loki-runtime-metrics.yml', root)
    rules = reviewed_file(root / 'config/observability/runtime-rules/fake/repoguard-runtime.yml', root)
    require(hashlib.sha256(config.read_bytes()).hexdigest() == RUNTIME_CONFIG_SHA
        and hashlib.sha256(rules.read_bytes()).hexdigest() == RUNTIME_RULES_SHA, 'production_runtime_configuration_changed')
    for target, expected in [('/etc/loki/loki.yml', str(config)),
            ('/etc/loki/runtime-rules', str(rules.parent.parent))]:
        matches = [mount for mount in loki['Mounts'] if mount['Destination'] == target]
        require(len(matches) == 1 and matches[0]['Type'] == 'bind' and not matches[0]['RW']
            and matches[0]['Source'] == expected, 'runtime_bind_mount_changed')
    volumes = {'loki': data_mount(loki, '/loki', host), 'alloy': data_mount(alloy, '/var/lib/alloy/data', host)}
    require(sum(item['usedBytes'] for item in volumes.values()) <= 256 * 1024 * 1024, 'backup_exceeds_reviewed_data_budget')
    require(shutil.disk_usage(root).free >= 2 * 1024 ** 3, 'insufficient_disk_headroom')
    # Resolve secrets only inside Docker Compose; no resolved environment is emitted or saved.
    effective = json.loads(host.compose(root, reviewed, 'config', '--format', 'json'))
    for role, target in [('loki', '/loki'), ('alloy', '/var/lib/alloy/data')]:
        service = effective['services'][role]
        require(service['image'] == containers[role]['Config']['Image'], 'effective_image_differs_from_running')
        matches = [mount for mount in service['volumes'] if mount['target'] == target]
        require(len(matches) == 1 and matches[0]['type'] == 'volume', 'effective_data_mount_changed')
        logical = matches[0]['source']
        require(effective['volumes'][logical]['name'] == volumes[role]['name'], 'effective_volume_differs_from_running')
        volumes[role]['logicalName'] = logical
    key = Path('/etc/repoguard/backup-password')
    require(key.is_file() and not key.is_symlink() and key.stat().st_uid == 0
        and stat.S_IMODE(key.stat().st_mode) == 0o600 and key.stat().st_size >= 32, 'protected_backup_key_unavailable')
    return {'formatVersion': 1, 'productionWrites': 0, 'state': 'preflight_passed',
        'source': manifest['source'], 'candidateImage': manifest['image'],
        'baselineImages': {role: containers[role]['Config']['Image'] for role in containers},
        'containerIds': {role: containers[role]['Id'] for role in containers},
        'volumes': volumes, 'composeFiles': [{'path': str(path), 'sha256': hashlib.sha256(path.read_bytes()).hexdigest()}
            for path in reviewed], 'runtimeConfigSha256': RUNTIME_CONFIG_SHA, 'runtimeRulesSha256': RUNTIME_RULES_SHA,
        'memoryLimitBytes': loki['HostConfig']['Memory'], 'cpuLimitNanoCpusPreserved': loki['HostConfig']['NanoCpus'],
        'backupKeyReady': True, 'requiresExplicitProductionAuthorization': True}


def preflight_command(args):
    manifest = source_from_args(args)
    print(json.dumps(production_preflight(manifest, allow_candidate=True)))


def source_arguments(parser):
    parser.add_argument('--repository', required=True)
    parser.add_argument('--source-sha', required=True)
    parser.add_argument('--run-id', type=int, required=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    fetch = commands.add_parser('fetch', help='Download and independently verify a manual-main source release')
    source_arguments(fetch)
    fetch.add_argument('--output', required=True)
    fetch.set_defaults(handler=fetch_source)
    preflight = commands.add_parser('preflight', help='Read current production metadata without stopping or modifying services')
    source_arguments(preflight)
    preflight.add_argument('--run-attempt', type=int, required=True)
    preflight.add_argument('--manifest', required=True)
    preflight.add_argument('--manifest-sha', required=True)
    preflight.set_defaults(handler=preflight_command)
    args = parser.parse_args()
    args.handler(args)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError, TypeError, subprocess.TimeoutExpired, OSError) as error:
        print(json.dumps({'state': 'rejected', 'reason': str(error) if isinstance(error, ValueError)
            else type(error).__name__}), file=sys.stderr)
        sys.exit(2)
