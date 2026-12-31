import importlib.util
import os
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('guard', Path(__file__).resolve().parents[2] / 'scripts/incremental-guard.py')
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


def report(**change):
    base = dict(samples=100, parsed=100, fallback=0, p95Ms=100, costMicros=100,
                tenant='t1', repository='r1', cohort='paired', model='fixture', currency='USD')
    return dict(observedAt=100, tenantViolations=0, newConfirmedHighRiskMisses=0,
                full=base, incremental={**base, **change})


class GuardTest(unittest.TestCase):
    def test_import_requires_same_explicit_scope(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'input.json'
            for key in ('tenant', 'repository', 'cohort', 'model', 'currency'):
                for value in ('other', ' padded', 'x\ny', '', None, 'x' * 129):
                    data = report(**{key: value})
                    if value != 'other':
                        data['full'][key] = value
                    path.write_text(guard.json.dumps(data))
                    self.assertEqual('invalid_or_stale', guard.evaluate(path, 101), key)
                data = report()
                for arm in ('incremental', 'full'):
                    del data[arm][key]
                    path.write_text(guard.json.dumps(data))
                    self.assertEqual('invalid_or_stale', guard.evaluate(path, 101))

    def paired(self, size=30):
        scope = dict(tenant='t1', repository='r1', cohort='paired', model='fixture', currency='USD')
        rows = [dict(**scope, caseId=f'private-{i}', latencyMs=i + 1, parsed=True, fallback=False,
                     costMicros=100) for i in range(size)]
        return dict(**scope, observedAt=100, tenantViolations=0, newConfirmedHighRiskMisses=0,
                    full=rows, incremental=[dict(r, costMicros=80) for r in reversed(rows)])

    def test_paired_evidence_round_trip(self):
        batch = self.paired()
        batch['incremental'][0].update(parsed=False, fallback=True)
        output = guard.metrics(guard.aggregate(batch, 101), 101)
        self.assertEqual('healthy', output['decision'])
        self.assertTrue(output['manualReviewCandidate'])
        self.assertEqual(29, output['full']['p95Ms'])
        self.assertEqual(600, output['savedMicros'])
        self.assertEqual(3.33, output['rates']['incremental']['fallbackPercent'])
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'report.json'
            source = Path(folder) / 'pairs.json'
            source.write_text(guard.json.dumps(batch))
            self.assertEqual(output, guard.generate(source, path, 101))
            self.assertNotIn('private-', path.read_text())
            self.assertEqual('healthy', guard.evaluate(path, 399))
            self.assertEqual('invalid_or_stale', guard.evaluate(path, 400))
            before = path.read_bytes()
            source.write_text('{"observedAt":100,"observedAt":101}')
            with self.assertRaises(ValueError):
                guard.generate(source, path, 102)
            self.assertEqual(before, path.read_bytes())
            self.assertEqual(['pairs.json', 'report.json'], sorted(p.name for p in Path(folder).iterdir()))

    def test_mismatched_or_duplicate_evidence_never_compares(self):
        for key, value in [('caseId', 'private-0'), ('caseId', 'unmatched'), ('tenant', 't2'),
                           ('repository', 'r2'), ('currency', 'EUR'), ('cohort', 'another'),
                           ('model', 'other'), ('latencyMs', 0), ('costMicros', True), ('fallback', 1)]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                data = self.paired()
                data['incremental'][0][key] = value
                guard.aggregate(data, 101)
        with self.assertRaises(ValueError):
            guard.aggregate(self.paired(), 400)

    def test_insufficient_samples_and_confirmed_misses_never_recommend_expansion(self):
        batch = self.paired(29)
        for misses, reason in [(0, 'warming'), (1, 'high_risk_miss')]:
            batch['newConfirmedHighRiskMisses'] = misses
            output = guard.metrics(guard.aggregate(batch, 101), 101)
            self.assertEqual(reason, output['decision'])
            self.assertFalse(output['manualReviewCandidate'])

    def test_exact_bounds_and_unequal_sample_sizes(self):
        self.assertEqual('healthy', guard.reason(report(samples=200, parsed=190, fallback=10,
                                                         costMicros=240, p95Ms=130), 101))
        for key, value, expected in [('parsed', 94, 'parse_drop'), ('fallback', 6, 'fallback_rise'),
                                     ('p95Ms', 131, 'latency_rise'), ('costMicros', 121, 'cost_rise')]:
            self.assertEqual(expected, guard.reason(report(**{key: value}), 101))

    def test_immediate_stop_precedes_minimum_sample_size(self):
        data = report(samples=1, parsed=1)
        self.assertEqual('warming', guard.reason(data, 101))
        data['newConfirmedHighRiskMisses'] = 1
        self.assertEqual('high_risk_miss', guard.reason(data, 101))
        data['tenantViolations'] = 1
        self.assertEqual('tenant_boundary', guard.reason(data, 101))

    def test_missing_invalid_and_stale_data(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'evidence'
            self.assertEqual('invalid_or_stale', guard.evaluate(path, 100))
            for item in (report(currency='EUR'), report(model='other'), report(cohort='other'),
                         report(samples=True), report(costMicros=None), report(parsed=101)):
                path.write_text(guard.json.dumps(item))
                self.assertEqual('invalid_or_stale', guard.evaluate(path, 100))
            path.write_text(guard.json.dumps(report()))
            self.assertEqual('healthy', guard.evaluate(path, 399))
            self.assertEqual('invalid_or_stale', guard.evaluate(path, 400))
            self.assertEqual('invalid_or_stale', guard.evaluate(path, 99))

    @unittest.skipUnless(hasattr(os, 'geteuid'), 'Linux ownership check')
    def test_never_reopens_after_revocation(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            permit = root / 'incremental.permit'
            permit.touch()
            self.assertEqual('unchanged', guard.enforce(root, 'healthy'))
            self.assertEqual('revoked', guard.enforce(root, 'cost_rise'))
            self.assertEqual('disabled', guard.enforce(root, 'healthy'))
            self.assertFalse(permit.exists())
            self.assertTrue((root / 'incremental.blocked').exists())


if __name__ == '__main__':
    unittest.main()
