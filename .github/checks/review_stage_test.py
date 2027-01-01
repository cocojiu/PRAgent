import json
from pathlib import Path
import runpy
import unittest

module = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'scripts/review-stage-report.py'))


class ReviewStageTest(unittest.TestCase):
    def setUp(self):
        self.event = dict(scope='repo_a', task='private_task', event='first', stage='model',
                          finishedMs=500, durationMs=10, result='ok', retry=False)
        self.data = dict(startMs=100, endMs=600, scope='repo_a', events=[self.event])

    def test_percentiles_parallel_calls_retries_and_redaction(self):
        rows = [dict(self.event, event=str(n), durationMs=n, retry=n > 80,
                     result='failed' if n <= 10 else 'ok') for n in range(1, 101)]
        result = module['report'](dict(self.data, events=rows + rows[:2]))
        self.assertEqual(2, result['duplicates'])
        self.assertEqual(1, result['tasks'])
        self.assertNotIn('private_task', json.dumps(result))
        self.assertNotIn('repo_a', json.dumps(result))
        self.assertEqual(dict(samples=100, failures=10, retries=20, failurePercent=10, retryPercent=20,
                              p50Ms=50, p95Ms=95, p99Ms=99), result['stages']['model'])
        self.assertIsNone(result['stages']['queue']['failurePercent'])

    def test_capture_scoped_stream_redelivery_and_volume(self):
        import hashlib
        scope = '1/team/demo'
        key = hashlib.sha256(scope.encode()).hexdigest()
        def event(n):
            stage = module['STAGES'][n % 9]
            return f"STAGE_V1 {key} {'a'*64} {n:036x} {stage} 110 12 failed true\n".encode()
        raw = b'other private logs\n' + b''.join(event(i) for i in range(9000)) + b'INFO repoguard.stages - ' + event(0)
        result = module['capture'](raw, scope, 100, 111)
        self.assertEqual(1, result['duplicates'])
        self.assertTrue(all(stage['samples'] == 1000 and stage['retries'] == 1000
                            and stage['failurePercent'] == 100 for stage in result['stages'].values()))
        self.assertNotIn(key, json.dumps(result))
        for bad in (event(0).replace(b'12 failed', b'11 failed'), event(1).replace(b'true', b'yes'),
                    event(1).replace(key.encode(), b'b'*64)):
            with self.assertRaises(ValueError):
                module['capture'](event(0) + bad, scope, 100, 111)
        with self.assertRaises(ValueError):
            module['capture'](event(1), '2/team/demo', 100, 111)

    def test_isolates_stages_and_rejects_conflicts(self):
        events = [dict(self.event, stage=k, event=k) for k in module['STAGES']]
        out = module['report'](dict(self.data, events=events))
        self.assertEqual(9, len(out['stages']))
        self.assertTrue(all(row['samples'] == 1 for row in out['stages'].values()))
        for change in (dict(durationMs=True), dict(finishedMs=600), dict(stage='other'),
                       dict(scope='repo_b'), dict(result='failed'), dict(retry=1), dict(body='private')):
            with self.assertRaises(ValueError):
                module['report'](dict(self.data, events=[self.event, dict(self.event, **change)]))


if __name__ == '__main__':
    unittest.main()
