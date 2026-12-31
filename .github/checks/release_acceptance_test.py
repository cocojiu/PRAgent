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


if __name__ == '__main__':
    unittest.main()
