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
