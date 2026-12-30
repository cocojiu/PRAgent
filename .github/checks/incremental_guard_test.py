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
                cohort='paired', model='fixture', currency='USD')
    return dict(observedAt=100, tenantViolations=0, newConfirmedHighRiskMisses=0,
                full=base, incremental={**base, **change})


class GuardTest(unittest.TestCase):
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
