"""Offline checks for time windows, local probes and opt-in host alerts."""
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch, Mock

if sys.platform == 'win32':
    sys.modules['fcntl'] = Mock()


def module(name):
    script = Path(__file__).resolve().parents[2] / 'scripts' / (name + '.py')
    spec = importlib.util.spec_from_file_location(name, script)
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


host = module('host-observation')
notify = module('disk-notify')
START = 1798560000  # Aligned to a five-minute slot.


def sample(**changes):
    data = dict.fromkeys(host.CHECKS, True)
    data.update(cpuPercent=20, edgeMs=10, diskFreeMiB=7000, ramFreeMiB=1000)
    data.update(changes)
    return data


class DiskAttributionTest(unittest.TestCase):
    disk = module('disk-maintenance')

    def test_reports_exact_calendar_growth_and_unknown_baselines(self):
        disk = self.disk
        day = host.datetime(2027, 1, 1).date()
        history = {'2026-12-25': dict(images=40, backups=15), '2026-12-02': dict(mysql=7)}
        values = dict.fromkeys(disk.CATEGORIES)
        values.update(images=35, mysql=9, backups=20)
        delta = disk.compare_usage(history, day, values)
        self.assertEqual((-5, 5, 2), (delta['7']['images'], delta['7']['backups'], delta['30']['mysql']))
        self.assertIsNone(delta['7']['mysql'])
        self.assertIsNone(delta['30']['images'])

    def test_failed_probe_does_not_hide_other_usage_or_invent_zero(self):
        disk = self.disk
        with patch.object(disk, 'docker_output', side_effect=['{"Type":"Images","Size":"1.2GB"}',
                                                             subprocess.TimeoutExpired('docker', 30), '/db']), \
                patch.object(disk, 'directory_bytes', side_effect=[1, 2, 3]):
            self.assertEqual(dict(images=1200000000, containerLogs=None, hostLogs=1, backups=2, mysql=3),
                             disk.attribute(Path('/opt/repoguard')))

    def test_daily_save_expires_old_days_and_never_persists_simulated_space(self):
        disk = self.disk
        now = host.datetime(2027, 1, 1, tzinfo=disk.BEIJING)
        old = {str(now.date() - host.timedelta(days=i)): dict.fromkeys(disk.CATEGORIES, i)
               for i in range(1, 32)}
        with tempfile.TemporaryDirectory() as folder, patch.object(disk, 'datetime', wraps=host.datetime) as clock, \
                patch.object(disk, 'attribute', return_value=dict.fromkeys(disk.CATEGORIES, 33)), \
                patch.object(disk, 'capacity_sample', return_value={'filesystems': [{'availableBytes': 10}]}), \
                patch.object(os, 'statvfs', create=True, return_value=Mock(f_frsize=1, f_blocks=100, f_bfree=10)), \
                patch.object(disk, 'read_json', return_value=old):
            root = Path(folder)
            path = root / '.deploy-state/disk-attribution.json'
            path.parent.mkdir()
            path.touch()
            clock.now.return_value = now
            result = disk.attribution_report(root, True, 100)
            saved = host.json.loads(path.read_text())
            self.assertEqual(31, len(saved))
            self.assertEqual(3, result['changeBytes']['30']['images'])
            self.assertNotIn('2026-12-01', saved)
            self.assertEqual(dict.fromkeys(disk.CATEGORIES, 33), saved['2027-01-01'])

    def test_simulation_is_bounded_and_no_write_is_default(self):
        disk = self.disk
        with tempfile.TemporaryDirectory() as folder, patch.object(disk, 'attribute', return_value=dict.fromkeys(disk.CATEGORIES)), \
                patch.object(disk, 'capacity_sample', return_value={'filesystems': [{'availableBytes': 10}]}), \
                patch.object(os, 'statvfs', create=True, return_value=Mock(f_frsize=1, f_blocks=100, f_bfree=10)), \
                patch.object(disk, 'write_json') as write:
            result = disk.attribution_report(Path(folder), False, 100)
            self.assertEqual(100, result['simulatedRootFreeBytes'])
            write.assert_not_called()


class ObservationTest(unittest.TestCase):
    def test_rolling_windows_cross_midnight_and_preserve_missing_slots(self):
        end = int(host.datetime(2026, 12, 31, tzinfo=host.ZONE).timestamp())
        state = {}
        for i in range(-288, 2):
            if i != -1:
                state = host.advance(state, end + 300 * i,
                                     sample(edgeMs=900 if i in (-288, 1) else 10, mysql=None if i == 0 else True))
        data = host.rolling(state, end)
        for size, window in zip((12, 72, 288), data['windows'], strict=True):
            self.assertEqual((end // 300 - size + 1, size, size - 1, 1, 10),
                             tuple(window[k] for k in ('startSlot', 'expected', 'sampled', 'missing', 'edgeP95Ms')))
            self.assertEqual(dict(ok=size - 2, unknown=1, failed=0, unknownReasons={'unspecified': 1}), window['checks']['mysql'])
        self.assertIsNone(data['resources'][-2])
        self.assertEqual([20, 1000, 7000], data['resources'][-1])
        self.assertIsNone(data['diskDays'])

    def test_disk_forecast_requires_complete_declining_series(self):
        for step, expected in ((0, None), (-1, None), (1, 10)):
            state = {}
            for i in range(288):
                state = host.advance(state, START + i * 300, sample(diskFreeMiB=2880 + (287 - i) * step))
            data = host.rolling(state, START + 287 * 300)
            self.assertEqual(expected, data['diskDays'])
            self.assertEqual(288, len(data['resources']))
            self.assertLess(len(host.json.dumps(data)), 60000)

    def test_rotation_spike_and_stale_snapshot_do_not_distort_forecast(self):
        def forecast(values, stale=False):
            state = dict(sampled=287 * 300, rows=[dict(sample(diskFreeMiB=value), slot=i)
                                                 for i, value in enumerate(values)])
            if stale:
                state['sampled'] = 284 * 300
            return host.rolling(state, 287 * 300)['diskDays']

        self.assertIsNone(forecast([5000] * 144 + [1000] * 144))
        declining = [2400 - i // 12 * 10 for i in range(288)]
        self.assertEqual(9, forecast(declining[:-1] + [0]))
        self.assertIsNone(forecast(declining, stale=True))

    def test_streak_does_not_bridge_a_gap_or_repeat_slot(self):
        state = {}
        for i in (0, 0, 1, 3, 4):
            state = host.advance(state, START + i * 300, sample(mysql=False))
            self.assertEqual([], state['alarms'])
        state = host.advance(state, START + 1500, sample(mysql=False))
        self.assertEqual(['mysql'], state['alarms'])
        self.assertEqual(5, len(state['rows']))
        for i in range(6, 9):
            state = host.advance(state, START + i * 300, sample(mysql=None))
        self.assertEqual(['mysql', 'unknown_mysql'], state['alarms'])
        self.assertEqual([], host.advance(state, START + 2700, sample())['alarms'])

    def test_next_day_check_requires_matching_complete_snapshot(self):
        midnight = int(host.datetime(2027, 1, 1, tzinfo=host.ZONE).timestamp())
        state = {}
        for offset in range(-288, 1):
            state = host.advance(state, midnight + offset * 300, sample(mysql=None if offset == -1 else True))
        date = '2026-12-31'
        data = dict(yesterday=host.report(state, date, midnight), stale=False,
                    today=host.report(state, '2027-01-01', midnight))
        self.assertEqual(1, host.check_day(data, date)['checks']['mysql']['unknown'])
        with patch.object(sys, 'argv', ['probe', 'check-day', '--date', date]), \
                patch.object(sys, 'stdin', io.StringIO(host.json.dumps(data))), \
                patch.object(sys, 'stdout', io.StringIO()) as output:
            self.assertEqual(0, host.main())
            self.assertIn('mysql failed=0 unknown=1', output.getvalue())
        with self.assertRaises(ValueError):
            host.check_day(data, '2027-01-01')
        for patch_data in (dict(stale=True), dict(today={'date': date}),
                           dict(yesterday=dict(data['yesterday'], sampled=287, missing=1))):
            with self.assertRaises(ValueError):
                host.check_day(dict(data, **patch_data), date)
        data['yesterday']['checks']['mysql']['ok'] = 288
        with self.assertRaises(ValueError):
            host.check_day(data, date)

    def test_daily_statistics_use_local_midnight_and_bound_history(self):
        midnight = int(host.datetime(2026, 12, 30, tzinfo=host.ZONE).timestamp())
        state = {}
        for i in range(-600, 1):
            if i != -2:
                state = host.advance(state, midnight + 300 * i, sample(edgeMs=99 if i == 0 else 8))
        yesterday = host.report(state, '2026-12-29', midnight)
        self.assertEqual((288, 287, 1, 8), tuple(yesterday[k] for k in ('expected', 'sampled', 'missing', 'edgeP95Ms')))
        self.assertEqual(99, host.report(state, '2026-12-30', midnight)['edgeP95Ms'])
        self.assertLessEqual(len(state['rows']), 576)

    def test_docker_errors_do_not_become_failed_health_checks(self):
        with patch.object(host.Path, 'read_text', side_effect=['cpu 1 0 1 3 0', 'cpu 2 0 1 4 0',
                                                             'MemTotal: 4096 kB\nMemAvailable: 1024 kB']), \
                patch.object(host.time, 'sleep'), patch.object(host.http.client, 'HTTPConnection') as http, \
                patch.object(subprocess, 'check_output', side_effect=['healthy', 'unhealthy', OSError(), 'starting']):
            http.return_value.getresponse.return_value.status = 302
            data = host.collect(Path.cwd())
            self.assertEqual([True, False, None, None, False], [data[key] for key in host.CHECKS])
            self.assertEqual({'mysql': 'inspect_error', 'rabbitmq': 'starting'}, data['unknownReasons'])
            self.assertEqual(50, data['cpuPercent'])
            http.return_value.request.assert_called_once_with('GET', '/healthz')

    def test_worker_unknown_reasons_preserve_legacy_samples_and_hide_diagnostics(self):
        worker = 'backend-worker'
        rows = [{worker: None}]
        with patch.object(subprocess, 'check_output', side_effect=[
            'starting', 'no_healthcheck', subprocess.TimeoutExpired('docker', 5),
            OSError('private diagnostic'), 'untrusted response', 'stopped', 'healthy'
        ]):
            for _ in range(7):
                value, reason = host.probe_container(worker)
                rows.append({worker: value, 'unknownReasons': {worker: reason}})
        counts = host.check_counts(rows, worker)
        self.assertEqual((1, 1, 6), (counts['ok'], counts['failed'], counts['unknown']))
        self.assertEqual(dict.fromkeys((*host.UNKNOWN_REASONS, 'unspecified'), 1), counts['unknownReasons'])

    def test_timeline_splits_at_gaps_and_requires_adjacent_lifecycle_evidence(self):
        rows = {i: sample(backend=value, lifecycle={'backend': [i, i // 2]})
                for i, value in enumerate([True, False, None, True, False, True, False])}
        del rows[5]
        latest, gap, recovered = host.timeline(rows, 7)['events']
        self.assertFalse(latest['restarted'])
        self.assertIsNone(gap['recovery'])
        self.assertEqual((1, 1, 1, 3), tuple(recovered[k] for k in ('start', 'failed', 'unknown', 'recovery')))
        self.assertTrue(recovered['restarted'] and recovered['imageChanged'])
        result = host.timeline({i: sample(edge=bool(i % 2)) for i in range(288)}, 288)
        self.assertEqual((24, 120), (len(result['events']), result['omitted']))

    def test_diagnostics_use_allowlisted_numeric_fields_and_no_raw_output(self):
        for oom in ('true', 'false'):
            evidence = {}
            response = 'stopped|private|private|' + oom + '|137|3|4'
            with patch.object(subprocess, 'check_output', return_value=response) as probe:
                self.assertEqual((False, None), host.probe_container('mysql', {}, evidence))
                self.assertNotIn('.Output', str(probe.call_args))
            row = sample(mysql=False, diagnostics=evidence, deploymentLock=True, ramFreeMiB=100,
                         diskFreeMiB=1000, cpuPercent=95)
            event = host.timeline({1: row, 2: sample()}, 3)['events'][0]
            self.assertEqual((137, 3, 4), (event['exitCode'], event['restartCount'], event['maxHealthFailures']))
            self.assertEqual(oom == 'true', 'oom_killed' in event['signals'])
            self.assertTrue({'cpu_high', 'memory_low', 'disk_low'} <= set(event['signals']))
            self.assertEqual('maintenance_lock', event['context'])
            self.assertNotIn('private', str(event))

    def test_read_only_lock_association(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            self.assertIsNone(host.deployment_active(root))
            (root / '.deploy.lock').touch()
            with patch.object(host.os, 'major', return_value=8, create=True), \
                    patch.object(host.os, 'minor', return_value=16, create=True), \
                    patch.object(Path, 'read_text') as locks:
                inode = (root / '.deploy.lock').stat().st_ino
                locks.return_value = f'1: FLOCK ADVISORY WRITE 10 08:10:{inode} 0 EOF'
                self.assertTrue(host.deployment_active(root))
                locks.return_value = ''
                self.assertFalse(host.deployment_active(root))

    def test_lifecycle_accepts_only_docker_metadata(self):
        lifecycle = {}
        with patch.object(host.subprocess, 'check_output', return_value='healthy|2026-12-31T23:00:00.123Z|sha256:' + 'f'*64):
            self.assertEqual((True, None), host.probe_container('mysql', lifecycle))
        self.assertEqual('f'*16, lifecycle['mysql'][1])
        with patch.object(host.subprocess, 'check_output', return_value='healthy|private|secret'):
            host.probe_container('backend', lifecycle)
        self.assertNotIn('backend', lifecycle)

    def test_notifications_are_deduplicated_and_require_recovery_evidence(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(notify.time, 'time', return_value=START), \
                patch.object(notify, 'request_json', return_value={'errcode': 0}) as send, \
                patch.object(notify, 'signed_url', return_value='unused'), \
                patch.object(notify, 'secure_path') if sys.platform == 'win32' else patch.dict(os.environ, {}):
            root = Path(folder)
            directory = root / '.deploy-state'
            directory.mkdir(mode=0o700)
            path = directory / 'host-observation.json'
            host.publish(path, dict(sampled=START, alarms=['edge'], rows=[sample(edge=False)]))
            self.assertTrue(notify.notify_host(root, {}, False))
            send.assert_not_called()
            self.assertTrue(notify.notify_host(root, {}, True))
            self.assertFalse(notify.notify_host(root, {}, True))
            path.unlink()
            self.assertTrue(notify.notify_host(root, {}, True))
            self.assertIn('telemetry_missing', str(send.call_args))
            host.publish(path, dict(sampled=START, alarms=[], rows=[sample()]))
            self.assertTrue(notify.notify_host(root, {}, True))
            self.assertIn('恢复', str(send.call_args))
            self.assertFalse(notify.notify_host(root, {}, True))

    @unittest.skipUnless(sys.platform == 'linux', 'Linux systemd host')
    def test_local_service_and_status(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(host, 'collect', return_value=sample()) as collect:
            root = Path(folder)
            directory = root / '.deploy-state'
            directory.mkdir(mode=0o700)
            with patch.object(host.time, 'time', return_value=START), \
                    patch.object(sys, 'argv', ['probe', 'sample', '--root', folder]):
                self.assertEqual(0, host.main())
                self.assertEqual(0, host.main())
                collect.assert_called_once()
            self.assertTrue((directory / 'host-observation-yesterday.json').is_file())
            with patch.object(host.time, 'time', return_value=START + 900), \
                    patch.object(sys, 'argv', ['probe', 'status', '--root', folder]):
                self.assertEqual(2, host.main())


class DailyAuditTest(unittest.TestCase):
    def setUp(self):
        self.audit = module('host-daily-audit')
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.now = int(host.datetime(2027, 1, 1, 0, 17, tzinfo=host.ZONE).timestamp())
        self.rows = [sample(slot=self.now // 300 - 291 + i) for i in range(288)]

    def save(self, rows):
        host.publish(self.root / 'host-observation.json', dict(rows=rows))

    def test_gap_repair_and_idempotent_service_failure(self):
        audit = self.audit.audit
        self.save(self.rows[1:])
        self.assertEqual([0], audit(self.root, self.now)['missingSlots'])
        self.rows[-1]['backend'] = None
        self.save(self.rows)
        record = audit(self.root, self.now + 30)
        self.assertEqual('DEGRADED', record['result'])
        self.assertEqual(['backend'], record['affected'])
        self.save([])
        with patch.object(self.audit.host, 'publish', side_effect=AssertionError):
            self.assertEqual(record, audit(self.root, self.now + 3600))

    @unittest.skipUnless(sys.platform == 'linux', 'Requires private file locking')
    def test_cli_is_offline_and_idempotent(self):
        directory = self.root / '.deploy-state'
        directory.mkdir(mode=0o700)
        host.publish(directory / 'host-observation.json', dict(rows=self.rows))
        with patch.object(host.time, 'time', return_value=self.now), patch.object(
                sys, 'argv', ['audit', '--root', str(self.root)]):
            self.assertEqual(0, self.audit.main())
            self.assertEqual(0, self.audit.main())
        self.assertEqual(0o600, (directory / 'host-daily-audit.json').stat().st_mode & 0o777)

    def test_duplicate_future_and_missing_days(self):
        audit = self.audit.audit
        self.save(self.rows + self.rows[:1])
        with self.assertRaises(ValueError):
            audit(self.root, self.now)
        with self.assertRaises(ValueError):
            audit(self.root, self.now, '2027-01-01')
        self.save(self.rows)
        self.assertEqual('OK', audit(self.root, self.now)['result'])
        later = self.now + 2 * 86400
        self.assertEqual('INCOMPLETE', audit(self.root, later)['result'])
        self.assertEqual('MISSED', audit(self.root, later, '2027-01-01')['result'])
        self.assertEqual('OK', audit(self.root, later, '2026-12-31')['result'])


if __name__ == '__main__':
    unittest.main()
