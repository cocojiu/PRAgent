import io
import runpy
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

check = runpy.run_path(str(Path(__file__).with_name('release_acceptance.py')))


class AcceptanceTest(unittest.TestCase):
    def setUp(self):
        self.manifest = dict(gitSha='a' * 40, schema=dict(requiredVersion=112))
        self.before = dict(memory=1000, disk=16000)
        self.after = dict(memory=1100, disk=15000,
                          services={s: 'healthy ' + 'a' * 40 for s in check['SERVICES']})
        self.output = io.StringIO()

    def verify(self, probe=lambda _: True):
        with redirect_stdout(self.output):
            return check['verify'](self.before, self.after, self.manifest, probe)

    def test_capacity_changes_and_public_probes(self):
        paths = []
        self.assertTrue(self.verify(lambda p: not paths.append(p)))
        self.assertEqual(['/actuator/health/liveness', '/actuator/health/readiness', '/'], paths)
        for expected in ('V112', '(-1000)', '(+100)'):
            self.assertIn(expected, self.output.getvalue())

    def test_mismatched_missing_and_unhealthy(self):
        for name in check['SERVICES']:
            previous = self.after['services'].pop(name)
            self.assertFalse(self.verify())
            for value in ('healthy ' + 'b' * 40, 'starting ' + 'a' * 40):
                self.after['services'][name] = value
                self.assertFalse(self.verify())
            self.after['services'][name] = previous

    def test_invalid_capacity_and_unreachable(self):
        self.assertFalse(self.verify(lambda p: p != '/'))
        self.assertFalse(self.verify(lambda p: int(p)))
        self.after['disk'] = None
        with self.assertRaises(ValueError):
            self.verify()

    def test_response_must_be_up(self):
        with patch.dict(check['public_check'].__globals__) as env:
            from unittest.mock import MagicMock
            opener = MagicMock()
            env['build_opener'] = opener
            response = opener.return_value.open.return_value.__enter__.return_value
            response.status = 200
            for body, expected in [(b'{"status":"DOWN"}', False), (b'{"status":"UP"}', True)]:
                response.read.return_value = body
                self.assertEqual(expected, check['public_check']('/actuator/health/readiness'))


class ObserverTest(unittest.TestCase):
    def setUp(self):
        import sys
        from unittest.mock import Mock
        with patch.dict(sys.modules, {'fcntl': Mock()}):
            self.obs = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'scripts/release-observer.py'))

    @staticmethod
    def sample(slot):
        return dict(slot=slot, edge=True, backend=True, mysql=True, rabbitmq=True, cpuPercent=10,
                    edgeMs=10 if slot < 400 else 15, ramFreeMiB=1024, diskFreeMiB=8192,
                    **{'backend-worker': True})

    @staticmethod
    def query(scope, start, end):
        return [dict(id=f'{start}-{i}', durationMs=500, slot=start, success=True) for i in range(20)]

    def test_three_closed_windows_and_new_cutover(self):
        state = {}
        for slot in range(112, 690):
            sha = 'a'*40 if slot < 400 else None if slot == 400 else 'b'*40
            state = self.obs['advance'](state, self.sample(slot), sha, '1/team/demo', self.query)
            if slot == 412:
                self.assertEqual({}, state['reports'])
        self.assertEqual({'1', '6', '24'}, set(state['reports']))
        for report in state['reports'].values():
            self.assertEqual('REVIEW_ROLLBACK', report['decision'])
            self.assertEqual(['edgeP95Ms'], report['warnings'])
            self.assertEqual(400, report['cutoverSlot'])
        self.assertEqual({}, self.obs['advance'](state, self.sample(690), 'c'*40, '1/team/demo', self.query)['reports'])

    def test_missing_sample_and_mixed_identity(self):
        state = {}
        for slot in range(388, 414):
            if slot != 394:
                state = self.obs['advance'](state, self.sample(slot), ('a' if slot < 400 else 'b')*40,
                                            '1/team/demo', self.query)
        self.assertEqual('INSUFFICIENT_EVIDENCE', state['reports']['1']['decision'])
        line = 'true|2020-01-01T00:00:00Z|' + 'b'*40 + '\n'
        with patch('subprocess.check_output', return_value=line*2 + line.replace('b', 'c')):
            self.assertIsNone(self.obs['revision'](1700000000))
        with patch('subprocess.check_output', return_value=line*3):
            self.assertEqual('b'*40, self.obs['revision'](1700000000))
            self.assertIsNone(self.obs['revision'](1))

    def test_recovery_keeps_samples_and_separates_long_reviews(self):
        state = {}
        def unavailable(*args):
            raise TimeoutError()
        for slot in range(388, 414):
            state = self.obs['advance'](state, self.sample(slot), ('a' if slot < 400 else 'b')*40,
                                        '1/team/demo', unavailable)
        self.assertEqual('query_unavailable', state['reports']['1']['reason'])
        self.assertEqual(413, state['rows'][-1]['slot'])
        def recovered(*args):
            return self.query(*args) + [dict(crossing=True, success=False, durationMs=8000000)]
        state = self.obs['advance'](state, self.sample(414), 'b'*40, '1/team/demo', recovered)
        report = state['reports']['1']
        self.assertEqual([20, 20], report['samples'])
        self.assertEqual(1, report['tasks'][1]['crossingFailed'])
        self.assertEqual(0, report['tasks'][1]['failed'])
        self.assertEqual('REVIEW_ROLLBACK', report['decision'])
        state = self.obs['advance'](state, self.sample(415), 'c'*40, '1/team/demo', recovered)
        self.assertEqual(400, state['history'][0]['cutover'])
        self.assertEqual(['edgeP95Ms'], state['history'][0]['reports']['1']['warnings'])
        self.assertNotIn('reviews', str(state['history']))

    def test_failures_and_insufficient_evidence_remain_visible(self):
        def failures(*args):
            return [dict(row, success=False) for row in self.query(*args)]
        state = {}
        for slot in range(388, 419):
            state = self.obs['advance'](state, self.sample(slot), ('a' if slot < 400 else 'b')*40,
                                        '1/team/demo', failures)
        report = state['reports']['1']
        self.assertEqual('insufficient_successes', report['reason'])
        self.assertEqual(20, report['tasks'][1]['failed'])
        self.assertEqual('INSUFFICIENT_EVIDENCE', report['decision'])

    def test_query_is_scoped_and_read_only(self):
        with patch('subprocess.check_output', return_value='1\t200\t1\t150\t0\n2\t200\t0\t3000000\t1\n') as run:
            with self.assertRaises(ValueError):
                self.obs['reviews']("1/name'/repo", 200, 202)
            run.assert_not_called()
            self.assertEqual(150, self.obs['reviews']('1/team/demo', 200, 202)[0]['durationMs'])
            sql = run.call_args.kwargs['input']
            for clause in ('READ ONLY', "tenant_id=1", "organization='team'", "repository='demo'", 'LIMIT 10001'):
                self.assertIn(clause, sql)


class ComparisonTest(unittest.TestCase):
    def setUp(self):
        script = Path(__file__).resolve().parents[2] / 'scripts' / 'compare-release-observations.py'
        self.cli = runpy.run_path(str(script))

        def fixture(start, revision):
            window = dict(hours=1, startSlot=start, expected=12, sampled=12, missing=0, edgeP95Ms=10,
                          peakCpuPercent=30.5, minRamFreeMiB=1000,
                          checks={key: dict(ok=12, failed=0, unknown=0) for key in self.cli['SERVICES']})
            group = dict(scope='repo1', revision=revision * 40, startSlot=start, reviews=[
                dict(id=revision + str(i), slot=start + i % 12, durationMs=100, success=True) for i in range(21)])
            return dict(stale=False, latest=dict(slot=start + 11), windows=[window]), group

        self.before, base = fixture(100, 'a')
        self.after, candidate = fixture(113, 'b')
        self.evidence = dict(before=base, after=candidate, hours=1, cutoverSlot=112)

    def compare(self):
        return self.cli['compare'](self.before, self.after, self.evidence)

    def test_sub_millipercent_regression_keeps_evidence(self):
        for side, size in [('before', 1000), ('after', 999)]:
            group = self.evidence[side]
            group['reviews'] = [dict(id=side + str(i), success=i > 0, slot=group['startSlot'], durationMs=100)
                                for i in range(size)]
        result = self.compare()
        metric = result['metrics']['reviewFailurePercent']
        self.assertIn('reviewFailurePercent', result['warnings'])
        self.assertEqual([1, 1], metric['failed'])
        self.assertGreater(metric['delta'], 0)
        self.assertEqual([1000, 999], result['samples'])

    def test_cli_with_collector_windows(self):
        import json
        import subprocess
        import sys
        import tempfile
        from unittest.mock import Mock

        script = Path(self.cli['__file__'])
        with patch.dict(sys.modules, {'fcntl': Mock()}):
            host = runpy.run_path(str(script.with_name('host-observation.py')))
        with tempfile.TemporaryDirectory() as temp:
            paths = [Path(temp) / name for name in ('before', 'after', 'evidence')]
            paths[2].write_text(json.dumps(self.evidence))
            for latency, missing, code in [(10, False, 0), (12, False, 1), (10, True, 2)]:
                for path, start in zip(paths, (100, 113)):
                    rows = [dict.fromkeys(host['CHECKS'], True) | dict(slot=start + i, cpuPercent=20,
                            ramFreeMiB=1000, diskFreeMiB=5000, edgeMs=10 if start == 100 else latency)
                            for i in range(12)]
                    now = (start + 11) * 300
                    window = host['rolling'](dict(rows=rows[int(missing):], sampled=now), now)
                    path.write_text(json.dumps(dict(window, stale=False, latest=rows[-1])))
                result = subprocess.run([sys.executable, '-I', '-B', script, *paths], capture_output=True,
                                        text=True, timeout=15)
                self.assertEqual(code, result.returncode, result.stderr)
                if code != 2:
                    self.assertEqual(['edgeP95Ms'] if code else [], json.loads(result.stdout)['warnings'])

    def test_regression_and_private_output(self):
        self.assertEqual([], self.compare()['warnings'])
        window = self.after['windows'][0]
        window.update(edgeP95Ms=12, peakCpuPercent=40.5, minRamFreeMiB=800)
        window['checks']['edge'].update(ok=11, failed=1)
        rows = self.evidence['after']['reviews']
        rows[0].update(success=False, durationMs=50000)
        for row in rows[1:]:
            row['durationMs'] = 120
        report = self.compare()
        self.assertEqual(120, report['metrics']['reviewP95Ms']['after'])
        self.assertNotIn('repo1', str(report))
        self.assertCountEqual(report['warnings'], ['edgeP95Ms', 'peakCpuPercent', 'minRamFreeMiB',
                                                  'edgeFailurePercent', 'reviewFailurePercent', 'reviewP95Ms'])

    def test_reject_incomparable_samples(self):
        group = self.evidence['after']
        window = self.after['windows'][0]
        for obj, changes in [
            (self.after, dict(stale=True)), (self.evidence, dict(cutoverSlot=113)),
            (group, dict(scope='repo2')), (group, dict(revision='a' * 40)),
            (group, dict(reviews=group['reviews'][:19])), (group, dict(startSlot=114)),
            (window, dict(missing=1)), (window, dict(peakCpuPercent=float('nan'))),
            (window['checks']['backend'], dict(ok=11, unknown=1)),
            (group['reviews'][0], dict(slot=112)), (group['reviews'][0], dict(id='a1')),
            (group['reviews'][0], dict(id='b1')), (group['reviews'][0], dict(durationMs=True))
        ]:
            with self.subTest(changes=changes), patch.dict(obj, changes), self.assertRaises(ValueError):
                self.compare()


class PreflightTest(unittest.TestCase):
    def setUp(self):
        self.ops = runpy.run_path(str(Path(__file__).with_name('operations_preflight.py')))
        services = self.ops['SERVICES']
        self.host = dict(stale=False, alarms=[], today=dict(date='1970-01-02'),
                         latest=dict(dict.fromkeys(services, True), slot=288, diskFreeMiB=8192, ramFreeMiB=512),
                         yesterday=dict(date='1970-01-01', expected=288, sampled=288, missing=0,
                                        checks={s: dict(ok=288, failed=0, unknown=0) for s in services}))
        self.evidence = dict(mainSha='a'*40, version='v1', runId=12, schema=112, rehearsedSchema=112,
                             backup='READY', restoreVerified=True, dockerReady=True,
                             minimumAvailableBytes=8*1024**3, observedAt=86400)
        digest = 'sha256:' + 'a'*64
        self.manifest = dict(formatVersion=1, gitSha='a'*40, version='v1',
            source=dict(repository='cocojiu/PRAgent', workflow='.github/workflows/release-images.yml',
                        ref='refs/heads/main', event='push', runId=12, runAttempt=1),
            schema=dict(requiredVersion=112, minimumRollbackVersion=100),
            checks=dict(backendScan='passed', frontendScan='passed', backendSbom='attested', frontendSbom='attested'),
            images={s: dict(source=dict(repository='ghcr.io/cocojiu/pragent-'+s, digest=digest),
                            imageId=digest, platform='linux/amd64') for s in ('backend', 'frontend')})

    def test_all_blockers_and_recovered_unknown(self):
        def assess():
            return self.ops['assess'](self.host, self.evidence, self.manifest, 86400)
        self.assertEqual([], assess())
        self.host['yesterday']['checks']['backend-worker'].update(ok=287, unknown=1)
        self.assertEqual(['history_backend-worker'], assess())
        self.evidence.update(schema=111, backup='OLD', dockerReady=False, mainSha='b'*40,
                             minimumAvailableBytes=1, observedAt=0)
        self.host['latest'].update(slot=280, ramFreeMiB=1, edge=False)
        self.assertCountEqual(assess(), ['history_backend-worker', 'schema_requires_review', 'backup', 'docker',
                                        'release_identity', 'minimumAvailableBytes', 'stale_evidence',
                                        'stale_host', 'ramFreeMiB', 'unhealthy_service'])

    def test_post_release_acceptance_states(self):
        ops = runpy.run_path(str(Path(__file__).with_name('operations_acceptance.py')))
        now = 86400 * 4
        self.host['today']['date'] = '1970-01-05'
        self.host['yesterday']['date'] = '1970-01-04'
        self.host['latest']['slot'] = now // 300
        self.evidence.update(observedAt=now, services={s: 'healthy ' + 'a'*40 for s in ops['SERVICES']})
        observer = ObserverTest()
        observer.setUp()
        state = {}
        for slot in range(112, 690):
            row = observer.sample(slot)
            row['edgeMs'] = 10
            state = observer.obs['advance'](state, row, ('b' if slot < 400 else 'a')*40,
                                            '1/team/demo', observer.query)
        quality = dict(current='a'*40, observedSlot=now // 300, cutover=400, reports=state['reports'])

        def outcome(verified=True):
            return ops['evaluate'](self.host, self.evidence, self.manifest, quality, now, verified)['result']

        self.assertEqual('READY', outcome())
        self.check_cli(ops, now, quality)
        with patch.dict(self.evidence, simulation=True):
            self.assertEqual('INSUFFICIENT_EVIDENCE', outcome())
        with patch.dict(self.evidence, minimumAvailableBytes=8589934591):
            self.assertEqual('BLOCKED', outcome())
        with patch.dict(self.host['latest'], ramFreeMiB=511):
            self.assertEqual('BLOCKED', outcome())
        self.assertEqual('INSUFFICIENT_EVIDENCE', outcome(None))
        self.assertEqual('BLOCKED', outcome(False))
        with patch.dict(self.evidence['services'], {'repoguard-backend-worker': 'healthy ' + 'b'*40}):
            self.assertEqual('BLOCKED', outcome())
        with patch.dict(self.evidence, restoreVerified=False):
            self.assertEqual('BLOCKED', outcome())
        with patch.dict(self.host['yesterday'], missing=1, sampled=287):
            self.assertEqual('BLOCKED', outcome())
        with patch.dict(quality, observedSlot=now // 300 - 3):
            self.assertEqual('INSUFFICIENT_EVIDENCE', outcome())
        with patch.dict(quality, current='b'*40):
            self.assertEqual('BLOCKED', outcome())
        with patch.dict(quality['reports'], {'6': dict(hours=6, decision='INSUFFICIENT_EVIDENCE')}):
            self.assertEqual('INSUFFICIENT_EVIDENCE', outcome())
        with patch.dict(quality['reports']['24']['metrics']['edgeP95Ms'], after=15, delta=5):
            self.assertEqual('BLOCKED', outcome())
            with patch.dict(quality['reports']['24'], warnings=['edgeP95Ms'], decision='REVIEW_ROLLBACK'):
                self.assertEqual('WARNING', outcome())
                with patch.dict(self.evidence, backup='FAILED'):
                    self.assertEqual('BLOCKED', outcome())

    def check_cli(self, ops, now, quality):
        import json
        import tempfile
        with tempfile.TemporaryDirectory() as directory, patch('time.time', return_value=now):
            paths = [Path(directory) / f'{n}.json' for n in range(4)]
            for path, data in zip(paths, (self.host, self.evidence, self.manifest, quality)):
                path.write_text(json.dumps(data), encoding='utf-8')
            argv = ['acceptance', *map(str, paths)]

            def call(code, state, verify=True):
                output = io.StringIO()
                with patch('sys.argv', argv + (['--verify'] if verify else [])), redirect_stdout(output):
                    self.assertEqual(code, ops['main']())
                self.assertEqual(state, json.loads(output.getvalue())['result'])

            with patch('subprocess.check_output') as remote:
                call(3, 'INSUFFICIENT_EVIDENCE', False)
                remote.assert_not_called()
            with patch.dict(ops['preflight'], signature=lambda *_: True):
                call(0, 'READY')

            def replace(path, manifest):
                path.write_text(json.dumps(dict(manifest, version='swapped')), encoding='utf-8')
                return True
            with patch.dict(ops['preflight'], signature=replace):
                call(2, 'BLOCKED')

    def test_wrong_attestation_attempt(self):
        import json
        for attempt in (1, 2):
            url = f'https://github.com/cocojiu/PRAgent/actions/runs/12/attempts/{attempt}'
            value = dict(runDetails=dict(metadata=dict(invocationId=url)))
            proof = [dict(verificationResult=dict(statement=dict(predicate=value)))]
            with patch('subprocess.check_output', return_value=json.dumps(proof)):
                self.assertEqual(attempt == 1, self.ops['signature'](Path('manifest.json'), self.manifest))


if __name__ == '__main__':
    unittest.main()
