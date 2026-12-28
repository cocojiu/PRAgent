package com.repoguard.agent.quality;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises the backup client on local files with a bounded remote transport double. */
class ScheduledMysqlBackupPullTest {
    @TempDir Path temporaryDirectory;

    @ParameterizedTest
    @ValueSource(strings = {"native", "windows-path", "posix-path", "integrity", "unsafe-catalog", "release", "diagnostics", "tables", "pitr", "inventory", "planning", "capacity", "alerts"})
    void checksArchiveIntegrityForDownloadAndDeployment(String scenario) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("scripts/scheduled-mysql-backup.py"))) {
            root = root.getParent();
        }
        assertThat(root).as("repository root").isNotNull();
        String python = System.getProperty("repoguard.python.executable",
            System.getProperty("os.name").startsWith("Windows") ? "python" : "python3");
        Process process = new ProcessBuilder(python, "-B", "-",
            root.resolve("scripts/scheduled-mysql-backup.py").toString(), scenario,
            temporaryDirectory.toString()).directory(root.toFile()).redirectErrorStream(true).start();
        // Pass the fixture verbatim, including JSON quotes, across Windows and Linux.
        try (var input = process.getOutputStream()) {
            input.write(CONTRACT.getBytes(StandardCharsets.UTF_8));
        }
        boolean completed = process.waitFor(25, TimeUnit.SECONDS);
        if (!completed) process.destroyForcibly();
        assertThat(completed).as("bounded native backup client contract").isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).withFailMessage(output).isZero();
        assertThat(output).contains("CASE PASS: " + scenario);
    }

    private static final String CONTRACT = """
        import hashlib, importlib.util, io, json, sys
        from contextlib import redirect_stdout
        from pathlib import Path, PurePosixPath, PureWindowsPath
        from unittest.mock import patch
        spec = importlib.util.spec_from_file_location('scheduled_backup', sys.argv[1])
        m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
        scenario, destination = sys.argv[2], Path(sys.argv[3]) / 'encrypted-copies'
        name = 'repoguard-20300101T000000Z.sql.gz.enc'
        body = bytes(range(256)) * 4
        entry = {'name': name, 'bytes': len(body), 'sha256': hashlib.sha256(body).hexdigest()}
        entries, commands = [entry], []
        download_body = body
        expected_remote = 'cat -- /opt/repoguard/backups/scheduled-mysql/' + name
        def transport(args, output, limit, timeout):
            assert args[:3] == ['ssh', '-o', 'BatchMode=yes']
            assert 'StrictHostKeyChecking=yes' in args
            assert args[-2] == 'configured-production-host'
            assert 0 < timeout <= 300
            commands.append(args[-1])
            if args[-1] == 'python3 /opt/repoguard/scripts/scheduled-mysql-backup.py catalog':
                content = json.dumps(entries).encode()
                assert limit == 64 * 1024
            else:
                assert args[-1] == expected_remote, args[-1]
                assert limit == len(body)
                content = download_body
            output.write(content)
            return len(content)
        def pull():
            with patch.object(m, 'bounded_command', side_effect=transport), redirect_stdout(io.StringIO()):
                m.pull('configured-production-host', destination)
        def rejected(reason):
            try: pull()
            except ValueError as error: assert str(error) == reason, str(error)
            else: raise AssertionError('invalid archive unexpectedly accepted')
        if scenario == 'windows-path':
            m.ROOT = PureWindowsPath('/opt/repoguard/backups/scheduled-mysql')
        elif scenario == 'posix-path':
            m.ROOT = PurePosixPath('/opt/repoguard/backups/scheduled-mysql')
        if scenario == 'alerts':
            import types, time, os
            alert = importlib.util.spec_from_file_location('alerts', Path(sys.argv[1]).with_name('disk-notify.py'))
            channel = importlib.util.module_from_spec(alert)
            with patch.dict(sys.modules, {'fcntl': types.SimpleNamespace()}):
                alert.loader.exec_module(channel)
            destination.mkdir()
            (destination/'.deploy-state').mkdir()
            (destination/'backup-status').mkdir()
            status = destination/'backup-status/status.json'
            now = int(time.time())
            state = dict(scope='mysql-logical-snapshot', state='success', finishedAtUnix=now,
                         restoreVerified=True, storageBudgetExceeded=False, metrics=dict(integrity=0, inspected=now))
            with patch.object(channel, 'secure_path'), patch.object(channel, 'signed_url', return_value='mock'), \
                 patch.object(channel, 'request_json', return_value={'errcode':0}) as send:
                m.atomic_json(status,state)
                assert channel.notify_backup(destination, {}, False) and not send.called
                assert channel.notify_backup(destination, {}, True)
                assert not channel.notify_backup(destination, {}, True)
                state['metrics']['integrity'] = 1
                state['metrics']['inspected'] = now - 1
                m.atomic_json(status,state)
                assert not channel.notify_backup(destination, {}, True)
                state['metrics']['inspected'] = now
                m.atomic_json(status,state)
                assert channel.notify_backup(destination, {}, True)
                assert not channel.notify_backup(destination, {}, True)
                assert send.call_count == 2 and '恢复' in send.call_args.args[1]['markdown']['title']
                due = (now - 43200) // 86400 * 86400 + 43200
                checked = due + 1800
                state.update(finishedAtUnix=checked)
                state['metrics'].update(inspected=checked, timerDue=due, timerChecked=checked,
                                        timerAt=due-86400, timerResult=3)
                m.atomic_json(status,state)
                assert channel.recovery_reasons(destination, checked)[0] == ['定时备份未按时触发']
                state['metrics'].update(timerAt=due+20, timerResult=1)
                m.atomic_json(status,state)
                assert channel.recovery_reasons(destination, checked) == ([], True)
                assert channel.recovery_reasons(destination, checked+7201)[1] is False
                assert channel.timer_health(dict(state['metrics'],timerResult=2),checked) == ('定时备份执行失败',False)
                assert channel.timer_health(dict(state['metrics'],timerResult=0),checked) == ('定时备份证据不足',False)
                assert channel.timer_health(dict(state['metrics'],timerAt=0),checked) == ('定时备份未按时触发',False)
                assert channel.timer_health(state['metrics'],due+86400) == (None,False)
                assert channel.timer_health(state['metrics'],checked+86400) == ('定时备份记录过期',False)
                del state['metrics']['timerDue']
                assert channel.timer_health(state['metrics'],checked)[1] is False
        elif scenario == 'capacity':
            import os, time, runpy, types
            reserve = runpy.run_path(str(Path(sys.argv[1]).with_name('binlog-retention.py')))['reserve']
            destination.mkdir()
            def pair(n):
                path = destination / f'repoguard-binlog-{n:06d}-{n:06d}-20300101T000000Z.tar.gz.enc'
                path.write_bytes(body)
                Path(str(path)+'.sha256').write_text(entry['sha256']+'  '+path.name+'\\n')
                ack = Path(str(path)+'.ack')
                ack.write_text(entry['sha256']+'\\n', newline='')
                old = time.time()-8*86400
                os.utime(ack, (old, old))
                return path
            good, missing, corrupt, latest = map(pair, range(1,5))
            linked = pair(0)
            os.link(linked, destination/'pinned')
            fresh = pair(5)
            os.utime(str(fresh)+'.ack', None)
            Path(str(missing)+'.ack').unlink()
            corrupt.write_bytes(body[::-1])
            with patch.object(m.shutil, 'disk_usage', return_value=types.SimpleNamespace(free=2**34)):
                reserve(destination, '000004', 100, 2**24, False)
                assert good.exists()
                reserve(destination, '000004', 100, 2**24, True)
                assert not good.exists() and all(p.exists() for p in (missing, corrupt, latest, linked))
                reserve(destination, '000006', 100, 2**24, True)
                assert fresh.exists() and linked.exists()
                try: reserve(destination, '000004', 100, 1024, False)
                except ValueError as e: assert str(e) == 'binlog_budget_exhausted'
                else: raise AssertionError('budget ignored')
        elif scenario == 'planning':
            import runpy
            module = runpy.run_path(str(Path(sys.argv[1]).with_name('backup-plan.py')))
            plan = module['offsite']
            config = dict(secrets=['DEPLOY_SSH_KEY','DEPLOY_KNOWN_HOSTS','REPOGUARD_BACKUP_ENCRYPTION_PASSWORD'],
                          variables=['DEPLOY_HOST','DEPLOY_USER','DEPLOY_PATH','REPOGUARD_BACKUP_ROLE_ARN'] +
                            ['REPOGUARD_BACKUP_'+prefix+key for prefix in ('','REPLICA_')
                             for key in ('BUCKET','REGION','KMS_KEY_ID')],
                          independentTargets=True, kmsRegionsMatch=True, complianceLock=True,
                          fullBytes=2**30, binlogBytes=2**29, lockDays=30, retentionDays=31,
                          primaryRate='0.025', replicaRate='0.015', currency='USD', monthlyLimit='19.84')
            result = plan(config)
            assert result['status'] == 'OFFLINE_ONLY' and not result['blockers']
            assert result['storageMonthly'] == '19.84' and result['twoCopyBytes'] == 992*2**30
            assert result['dailyUploads'] == 56 and result['lockedBytes'] == 960*2**30
            assert result['budgetWarning'] and all(s['overBudget'] for s in result['growthScenarios'])
            assert [s['storageMonthly'] for s in result['growthScenarios']] == ['21.83','24.80','29.76']
            assert result['growthScenarios'][1]['twoCopyBytes'] == 1240*2**30
            edge = plan(dict(config,monthlyLimit='21.83'))
            assert not edge['budgetWarning'] and not edge['growthScenarios'][0]['overBudget']
            assert edge['growthScenarios'][1]['overBudget']
            assert 'storage_over_budget' in plan(dict(config,monthlyLimit='19.83'))['blockers']
            assert 'targets_not_confirmed' in plan(dict(config,independentTargets=False))['blockers']
            assert 'lock_not_confirmed' in plan(dict(config,complianceLock=False))['blockers']
            assert 'kms_region_not_confirmed' in plan(dict(config,kmsRegionsMatch=False))['blockers']
            missing = plan(dict(config,secrets=[],variables=config['variables']+config['secrets']))
            assert missing['status'] == 'BLOCKED' and 'DEPLOY_SSH_KEY' in missing['missing']
            for invalid in [dict(lockDays=29),dict(lockDays=32),dict(fullBytes=True),dict(replicaRate='NaN'),
                            dict(binlogBytes=-1),dict(primaryRate='-1'),dict(currency='secret'),
                            dict(monthlyLimit='1e6'),dict(secrets='secret'),dict(extra='secret')]:
                try: plan(dict(config,**invalid))
                except ValueError: pass
                else: raise AssertionError('invalid plan accepted')
            assert 'secret' not in json.dumps(missing)
            import subprocess
            def cli(options, text=''):
                return subprocess.run([sys.executable,'-I','-B',str(Path(sys.argv[1]).with_name('backup-plan.py')),
                                       *options],input=text.encode(),capture_output=True,timeout=5)
            clean = cli(['offsite'],json.dumps(config))
            assert clean.returncode == 0 and json.loads(clean.stdout) == result
            for invalid in ['{"extra":"private-value","extra":1}', 'private-value'*6000]:
                error = cli(['offsite'],invalid)
                assert error.returncode == 2 and json.loads(error.stdout)['status'] == 'INVALID_INPUT_OR_INVENTORY'
                assert not error.stderr and b'private-value' not in error.stdout
            base = destination.resolve()
            snapshots = base/'backups/scheduled-mysql'
            snapshots.mkdir(parents=True)
            def audit():
                report = cli(['history',str(base)])
                assert not report.stderr and name.encode() not in report.stdout
                return report.returncode,json.loads(report.stdout)['status']
            assert audit() == (0,'EMPTY')
            checksum = snapshots/(name+'.sha256')
            checksum.write_bytes((entry['sha256']+'  '+name).encode())
            assert audit() == (2,'INVALID_INPUT_OR_INVENTORY')
            (snapshots/name).write_bytes(body)
            assert audit() == (0,'RESTORE_REQUIRED')
            (snapshots/name).write_bytes(body+b'corrupt')
            assert audit() == (2,'CHECKSUM_FAILED')
            assert (snapshots/name).read_bytes() == body+b'corrupt'
            for workflow, cron in [('backup','30 */6 * * *'),('binlog-archive','12 * * * *')]:
                content = Path('.github/workflows/production-mysql-'+workflow+'.yml').read_text(encoding='utf8')
                assert "cron: '"+cron+"'" in content
                assert all('secrets.'+key in content for key in config['secrets']+config['variables'])
        elif scenario == 'inventory':
            import os
            root = destination.resolve()
            root.mkdir()
            operations = root.parent / 'backup-operations'
            def inventory():
                return m.inventory_unverified(root, operations)
            assert inventory()['unverifiedPairs'] == 0
            archive = root/name
            checksum = root/(name+'.sha256')
            marker = root/(name+'.verified.json')
            archive.write_bytes(body)
            checksum.write_bytes(b'placeholder')
            marker.touch()
            assert inventory()['unverifiedPairs'] == 0
            marker.unlink()
            for release in ['release.01234567','release.abcdefgh']:
                folder = operations/release/'previous'/'unverified'
                folder.mkdir(parents=True)
                for member in [archive,checksum]:
                    os.link(member, folder/member.name)
            info = inventory()
            expected = len(body)+len(b'placeholder')
            assert info['unverifiedPairs'] == 1 and info['unverifiedLogicalBytes'] == expected
            assert info['unverifiedSharedFiles'] == 2 and info['budgetRemainingBytes'] == m.MAX_BYTES - expected
            assert info['filesystemFreeBytes'] > 0 and name not in json.dumps(info)
            assert info['unverifiedExternalFiles'] == 0 and info['unverifiedHistoryOnlyFiles'] == 0
            assert m.inventory_unverified(root,operations,verify=True)['checksumFailures'] == 1
            if hasattr(archive.stat(), 'st_blocks'):
                assert info['unverifiedAllocatedBytes'] == (archive.stat().st_blocks+checksum.stat().st_blocks)*512
                assert info['unverifiedHistoryOnlyBytes'] == 0
                assert info['unverifiedAllKnownBytes'] == info['unverifiedAllocatedBytes']
            checksum.write_text(entry['sha256']+'  '+name+'\\n',encoding='ascii',newline='')
            checked = m.inventory_unverified(root,operations,verify=True)
            assert checked['checksumFailures'] == 0 and checked['checksummedPairs'] == 1
            assert name not in json.dumps(checked) and entry['sha256'] not in json.dumps(checked)
            assert archive.read_bytes() == body and marker.exists() is False
            external = root.parent/'outside'
            os.link(archive,external)
            assert inventory()['unverifiedExternalFiles'] == 1
            archive.unlink()
            checksum.unlink()
            history = inventory()
            assert history['activeBytes'] == 0 and history['unverifiedHistoryOnlyFiles'] == 1
            if hasattr(external.stat(), 'st_blocks'):
                assert history['unverifiedHistoryOnlyBytes'] == (folder/checksum.name).stat().st_blocks*512
                assert history['unverifiedAllKnownBytes'] == history['unverifiedHistoryOnlyBytes']
            external.unlink()
            assert inventory()['unverifiedHistoryOnlyFiles'] == 2
            (folder/checksum.name).write_bytes(b'placeholder')
            assert inventory()['activeBytes'] == 0 and inventory()['unverifiedLogicalBytes'] == expected
            archive.touch()
            try: inventory()
            except FileNotFoundError: pass
            else: raise AssertionError('incomplete pair counted')
            if os.name == 'posix':
                checksum.symlink_to(archive)
                try: inventory()
                except ValueError: pass
                else: raise AssertionError('symlink counted')
        elif scenario == 'pitr':
            import runpy, struct, tarfile
            helper = runpy.run_path(str(Path(sys.argv[1]).with_name('mysql-pitr-preflight.py')))
            destination.mkdir()
            first, second, third = ['mysql-bin.%06d' % i for i in range(1,4)]
            def log(stamp):
                return (bytes([254]) + b'bin' + struct.pack('<IBIIIH', 1, 15, 1, 19, 23, 0)
                        + struct.pack('<IBIIIH', stamp, 4, 1, 19, 42, 0))
            def plan(pos=23):
                return helper['plan'](destination, first, pos, '1970-01-01 00:00:10')
            def rejects(reason, action):
                try: action()
                except ValueError as error: assert str(error) == reason, error
                else: raise AssertionError(reason)
            rejects('starting_binlog_not_found', plan)
            (destination/first).write_bytes(log(5))
            rejects('binlog_cutoff_not_covered', plan)
            rejects('invalid_binlog_start_position', lambda: plan(22))
            (destination/third).write_bytes(log(11))
            rejects('binlog_sequence_gap', plan)
            (destination/second).write_bytes(log(10)[:-1])
            rejects('truncated_binlog_header', plan)
            (destination/second).write_bytes(log(10))
            assert plan() == [first, second]
            def unpack(member, body=b''):
                data = io.BytesIO()
                with tarfile.open(fileobj=data, mode='w:gz') as archive:
                    info = tarfile.TarInfo(member)
                    info.size = len(body)
                    archive.addfile(info, io.BytesIO(body))
                data.seek(0)
                helper['unpack'](destination, data)
            rejects('unexpected_binlog_member', lambda: unpack('../base.sql'))
            rejects('duplicate_binlog', lambda: unpack(first))
            original = (destination/first).read_bytes()
            unpack(first, original)
            rejects('duplicate_binlog', lambda: unpack(first, original[:-1] + bytes([original[-1] ^ 1])))
            assert (destination/first).read_bytes() == original
        elif scenario == 'tables':
            import os, subprocess
            script = Path(sys.argv[1]).with_name('backup-data-digest.py')
            manifest = destination.with_suffix('.manifest')
            reference = destination.with_suffix('.json')
            manifest.write_bytes(b'z_private\\t3\\na_empty\\t0\\nm_other\\t1\\n')
            def dump(values, other='7'):
                sections = []
                for table, rows in [('z_private', values), ('m_other', [other]), ('a_empty', [])]:
                    sections.append(f'LOCK TABLES `{table}` WRITE;')
                    sections.extend(f'INSERT INTO `{table}` (`id`) VALUES ({x});' for x in rows)
                    sections.append('UNLOCK TABLES;')
                return ('\\n'.join(sections) + '\\n').encode()
            def run(data, *args):
                result = subprocess.run([sys.executable, '-B', str(script), '--manifest', str(manifest),
                                         '--temporary-directory', str(destination.parent), *args],
                                        input=data, capture_output=True, timeout=5,
                                        env=dict(os.environ, BACKUP_ENCRYPTION_PASSWORD='X'*32))
                assert result.returncode == 0 and not result.stderr and b'z_private' not in result.stdout
                return result.stdout.strip().split()
            sample = dump([1, 2, 2])
            baseline = run(sample)
            assert len(baseline) == 5 and run(sample, '--save-tables', str(reference)) == baseline
            def compare(data):
                return run(data, '--compare-tables', str(reference))
            reordered = compare(dump([2, 2, 1]))
            assert reordered[2:5] == baseline[2:] and reordered[5] == b'none'
            for changed in (dump([1, 1, 2]), dump(['1.0', 2, 2])):
                result = compare(changed)
                assert result[2] != baseline[2] and result[3:5] == baseline[3:] and result[5] == b'3'
            assert compare(dump([1, 3, 2], '8'))[5] == b'2,3'
            import runpy, tempfile
            digest = runpy.run_path(str(script))
            def usage(cost, *, other=1, operation='legacy_attempt', status='LEGACY', extra='', token=1, escaped=False):
                data = ('{"promptTokens": 1, "completionTokens": 2, "totalTokens": %d, '
                        '"legacyUnknown": false, "legacyUnpriced": false, "legacyEstimatedCost": %s%s}'
                        % (token, cost, extra))
                if escaped:
                    data = data.replace('"', chr(92) + '"')
                values = ["1", "'legacy-attempt:1'", "'2025-01-01'", "1", "1", repr(operation), "'legacy'",
                          "'legacy'", "'a'", repr(status), "3", "1.25000000", "'{}'", "'" + data + "'", "NULL", "NULL"]
                row = digest['USAGE_COLUMNS'] + ('(' + ','.join(values) + ');').encode()
                sql = (b'LOCK TABLES `llm_usage_call` WRITE;\\n' + row + b'\\nUNLOCK TABLES;\\n'
                       + b'LOCK TABLES `other` WRITE;\\nINSERT INTO `other` (`id`) VALUES (%d);\\nUNLOCK TABLES;\\n' % other)
                with tempfile.TemporaryDirectory(dir=destination.parent) as folder:
                    tables = {}
                    raw = digest['fingerprint'](io.BytesIO(sql), {b'llm_usage_call', b'other'}, b'X'*32, Path(folder), tables)
                    return raw[1], tables
            check = digest['changed_tables']
            raw, baseline = usage('1.25000000')
            exact, restored = usage('1.25')
            assert raw != exact and check(baseline, restored) == 'legacy_cost_equal'
            assert check(usage('0.00000001')[1], usage('1e-8')[1]) == 'legacy_cost_equal'
            assert check(usage('1.25000000', escaped=True)[1], usage('1.25', escaped=True)[1]) == 'legacy_cost_equal'
            assert check(baseline, usage('1.25000001')[1]) == '1'
            assert check(baseline, usage('"1.25"')[1]) == '1'
            assert check(baseline, usage('1.25', token=2)[1]) == '1'
            assert check(baseline, usage('1.25', other=2)[1]) == '1,2'
            assert check(usage('99999999999.12345678')[1], usage('99999999999.12346')[1]) == '1'
            for kwargs in [dict(operation='review'), dict(status='SETTLED'), dict(extra=', "legacyEstimatedCost": 1'),
                           dict(extra=', "nested": {}')]:
                assert check(usage('1.25000000', **kwargs)[1], usage('1.25', **kwargs)[1]) == '1'
        elif scenario == 'diagnostics':
            import time
            destination.mkdir()
            m.ROOT = destination.resolve()
            now = int(time.time())
            state = dict(scope='mysql-logical-snapshot', state='failed', startedAtUnix=now-10,
                         finishedAtUnix=now, reason='backup_command_failed')
            def inspect(**fields):
                m.atomic_json(m.ROOT / 'status.json', {**state, **fields})
                record, code = m.backup_status()
                assert code == 2 and record['status'] == 'FAILED' and not record['restoreVerified']
                assert 'private_value' not in json.dumps(record)
                return record
            assert 'stage' not in inspect(stage='private_value')
            assert 'stage' not in inspect(stage=['migration'])
            assert 'migration' not in inspect(stage='migration', migration='110 private_value')
            assert 'detail' not in inspect(stage='restore_ready', detail='private_value')
            assert 'stage' not in inspect()
            stage = 'restore_import'
            record = inspect(stage=stage, codes='141,141,1', container='oom', detail='restore_import_failed')
            assert record['codes'] == '141,141,1' and record['container'] == 'oom'
            assert record['detail'] == 'restore_import_failed'
            for invalid in ['private_value', '1,256,1', '1,2', [1,2,3]]:
                result = inspect(stage=stage, codes=invalid, container='private_value')
                assert 'codes' not in result and 'container' not in result
            assert 'codes' not in inspect(stage='migration', codes='0,0,1')
            import os, subprocess
            script = Path(sys.argv[1]).with_name('backup-prod-mysql.sh').read_text(encoding='utf-8')
            ready = script.split('failure_stage=restore_ready', 1)[1].split('failure_stage=restore_import', 1)[0]
            assert '--protocol=TCP --host=127.0.0.1' in ready
            if os.name == 'posix':
                pipeline = script.split('failure_stage=restore_import', 1)[1].split('failure_stage=restore_manifest', 1)[0]
                mocks = '''
                set -euo pipefail
                backup_path=dummy verify_container=fixture
                fail() { echo "FAILED_DETAIL=$1"; exit 1; }
                openssl() { return "$DECRYPT"; }
                gzip() { return "$INFLATE"; }
                docker() { if [[ "$1" == inspect ]]; then echo "private_value"; else return "$IMPORT"; fi; }
                '''
                for codes, reason in [('1,1,0', 'decryption'), ('141,1,0', 'decompression'), ('141,141,1', 'import')]:
                    env = dict(os.environ, **dict(zip(['DECRYPT','INFLATE','IMPORT'], codes.split(','))))
                    run = subprocess.run(['bash', '-c', mocks + pipeline], env=env, capture_output=True, text=True, timeout=5)
                    assert run.returncode == 1 and run.stdout.splitlines() == [
                        'FAILED_CODES=' + codes, 'FAILED_CONTAINER=unknown', 'FAILED_DETAIL=restore_' + reason + '_failed']
            mismatch = dict(stage='restore_digest', detail='restored_snapshot_data_mismatch')
            assert inspect(**mismatch, tables='2,3')['tables'] == '2,3'
            for invalid in ['private_value', '0', '1,', '1,' * 10 + '2', ['1']]:
                assert 'tables' not in inspect(**mismatch, tables=invalid)
            assert 'tables' not in inspect(stage='migration', tables='2')
            assert inspect(stage='migration', migration='110')['migration'] == '110'
            assert inspect(stage='restore_ready', detail='isolated_mysql_readiness_timeout')['detail'] == 'isolated_mysql_readiness_timeout'
        elif scenario == 'release':
            import time
            fields = dict(RESTORE_VERIFIED='true', MIGRATION_REHEARSAL='true',
                          MIGRATION_REHEARSAL_FROM='109', MIGRATION_REHEARSAL_TO='110', MIGRATION_REHEARSAL_COUNT='1')
            assert m.rehearsal_version(fields) == 110
            for change in [dict(RESTORE_VERIFIED='skipped'), dict(MIGRATION_REHEARSAL='false'),
                           dict(MIGRATION_REHEARSAL_COUNT='0'), dict(MIGRATION_REHEARSAL_TO='')]:
                try: m.rehearsal_version({**fields, **change})
                except ValueError: pass
                else: raise AssertionError('invalid rehearsal passed')
            destination.mkdir()
            m.ROOT = destination.resolve()
            now = int(time.time())
            state = dict(scope='mysql-logical-snapshot', state='success', startedAtUnix=now-600,
                         finishedAtUnix=now-60, restoreVerified=True, rehearsedSchema=110,
                         storageBudgetExceeded=False, retained=1, archive=entry)
            archive = m.ROOT / name
            marker = m.ROOT / (name + '.verified.json')
            archive.write_bytes(body)
            m.atomic_json(marker, entry)
            def check(**changes):
                m.atomic_json(m.ROOT / 'status.json', {**state, **changes})
                return m.verify_snapshot(110)
            assert check() == 'READY'
            import types
            def inspect(phase='success'):
                check(restoreVerified=False, state=phase, reason='private-message')
                unit = types.SimpleNamespace(returncode=0, stdout=(
                    'LoadState=loaded\\nActiveState=active\\nUnitFileState=enabled\\n'
                    'ExecStart={ argv[]=/usr/bin/python3 /opt/repoguard/scripts/scheduled-mysql-backup.py run ; private }'
                ).encode())
                with patch.dict(sys.modules, {'fcntl': types.SimpleNamespace(LOCK_SH=1, LOCK_NB=2, flock=lambda *args: None)}), \
                     patch.object(m.subprocess, 'run', return_value=unit), \
                     patch.object(Path, 'stat', autospec=True, side_effect=private_root), redirect_stdout(io.StringIO()) as out:
                    assert m.inspect_host(110) == 2
                value = out.getvalue()
                assert 'backup_service=legacy' in value and 'backup_snapshot=NOT_READY' in value
                assert 'private' not in value and name not in value and entry['sha256'] not in value
                return value
            original_stat = Path.stat
            def private_root(path, *args, **kwargs):
                if path == m.ROOT: return types.SimpleNamespace(st_mode=0o40700)
                return original_stat(path, *args, **kwargs)
            (m.ROOT / '.schedule.lock').touch()
            result = inspect()
            assert 'backup_archive=VERIFIED' in result and 'backup_retained=1' in result
            assert 'backup_rehearsal=unconfirmed' in result
            assert 'backup_timerRun=UNCONFIRMED' in result
            def evidence(delay=1, exit_code=0, active='inactive', **changes):
                trigger = (now-610) * 1000000
                timer = types.SimpleNamespace(stdout=f't {trigger}'.encode())
                service = types.SimpleNamespace(stdout=(
                    f't {trigger + delay*1000000}\\nt {(now-58)*1000000}\\ni 1\\ni {exit_code}\\ns "success"').encode())
                unit = types.SimpleNamespace(stdout=f's "{active}"'.encode())
                with patch.object(m.subprocess, 'run', side_effect=[timer, unit, service]):
                    return m.timer_evidence({**state, 'status':'SUCCESS_RECORDED', **changes})
            assert evidence() == dict(timerRun='MATCHED', timerTriggeredAtUnix=now-610, serviceExitStatus=0)
            assert evidence(exit_code=1)['timerRun'] == 'FAILED'
            assert evidence(active='failed')['timerRun'] == 'FAILED'
            assert evidence(active='deactivating')['timerRun'] == 'UNCONFIRMED'
            with patch.object(m.subprocess, 'run', side_effect=FileNotFoundError()):
                assert m.timer_evidence(state) == {'timerRun':'UNCONFIRMED'}
            assert evidence(delay=120)['timerRun'] == 'UNCONFIRMED'
            due = 1798459200  # 2026-12-28 20:00 Asia/Shanghai
            def scheduled(offset, result, age=1800):
                data = dict(timerRun=result, timerTriggeredAtUnix=due+offset)
                return m.scheduled_metrics(data, due+age)
            assert scheduled(-86400,'MATCHED')['timerResult'] == 3
            assert scheduled(-86400,'MATCHED',1799)['timerResult'] == 5
            assert scheduled(1,'MATCHED')['timerResult'] == 1
            assert scheduled(1,'FAILED')['timerResult'] == 2
            assert scheduled(1,'RUNNING',60)['timerResult'] == 4
            assert scheduled(1,'UNCONFIRMED')['timerResult'] == 0
            assert scheduled(2,'MATCHED',1)['timerResult'] == 0
            assert m.scheduled_metrics({}, due+1800)['timerResult'] == 0
            assert scheduled(1,'MATCHED')['timerDue'] == due
            assert scheduled(-due,'UNCONFIRMED')['timerResult'] == 3
            def bus(value):
                return types.SimpleNamespace(stdout=value.encode())
            with patch.object(m.subprocess, 'run', return_value=bus('t 0')):
                assert m.timer_evidence(state)['timerTriggeredAtUnix'] == 0
            with patch.object(m.subprocess, 'run', side_effect=[
                    bus(f't {(now-610)*1000000}'),bus('s "activating"'),bus(f't {(now-605)*1000000}')]):
                assert m.timer_evidence(dict(state,state='running'))['timerRun'] == 'RUNNING'
            assert evidence(startedAtUnix=now-900)['timerRun'] == 'UNCONFIRMED'
            assert evidence(finishedAtUnix=now-1)['timerRun'] == 'UNCONFIRMED'
            assert evidence(status='FAILED')['timerRun'] == 'UNCONFIRMED'
            assert 'backup_record=FAILED' in inspect('failed')
            assert check(restoreVerified=False) == 'RESTORE_NOT_VERIFIED'
            assert check(restoreVerified='true') == 'RESTORE_NOT_VERIFIED'
            assert check(rehearsedSchema=109) == 'SCHEMA_MISMATCH'
            assert check(startedAtUnix=now-130000, finishedAtUnix=now-120000) == 'STALE'
            assert check(storageBudgetExceeded=True) == 'STORAGE_LIMIT'
            assert check(state='failed') == 'FAILED'
            assert check(state='running') == 'RUNNING_RECORDED'
            archive.write_bytes(body[::-1])
            assert check() == 'ARCHIVE_MISMATCH'
            marker.unlink()
            assert check() == 'INVALID_MARKER'
            def monitor(expected, code=2):
                with patch.dict(sys.modules, {'fcntl': types.SimpleNamespace(LOCK_SH=1, LOCK_NB=2, flock=lambda *args: None)}), \
                     patch.object(Path, 'stat', autospec=True, side_effect=private_root), \
                     patch.object(sys, 'argv', ['backup', 'monitor']), redirect_stdout(io.StringIO()) as out:
                    assert m.main() == code
                    assert out.getvalue().strip() == 'backup_monitor=' + expected
            monitor('INVALID_MARKER')
            m.atomic_json(marker, entry)
            monitor('ARCHIVE_MISMATCH')
            archive.write_bytes(body)
            monitor('SUCCESS_RECORDED', 0)
            import runpy
            receipt = runpy.run_path(str(Path(sys.argv[1]).with_name('record-recovery-check.py')))['record']
            projection = m.ROOT / 'public'
            projection.mkdir(mode=0o755)
            receipt.__globals__['ROOT'] = projection
            original_lstat = Path.lstat
            def public_lstat(path):
                if path == projection and sys.platform == 'win32': return types.SimpleNamespace(st_mode=0o40755)
                return original_lstat(path)
            with patch.object(Path, 'lstat', autospec=True, side_effect=public_lstat):
                receipt('pitr','failed')
                receipt('pitr','passed',now-60,now-50,now-10,40,10)
                try: receipt('pitr','passed',now-20,now-50,now-10,40,10)
                except ValueError: pass
                else: raise AssertionError('invalid cutoff accepted')
            m.atomic_json(projection / 'offsite.json', dict(checked=now-20, passed=True))
            m.atomic_json(projection / 'binlog.json', dict(checked=now+100, passed=True))
            m.atomic_json(projection / 'status.json', dict(metrics={'at0':now-86400, 'size0':17,
                'space0':123, 'duration0':8, 'secret':'forbidden'}))
            with patch.object(m, 'PUBLIC_STATUS_ROOT', projection):
                with patch.object(m, 'timer_evidence', return_value={'timerTriggeredAtUnix':0}), \
                     patch.object(m.time, 'time', return_value=due+1800):
                    assert m.public_metrics(state, 'READY')['timerResult'] == 3
                metrics = m.public_metrics(state, 'ARCHIVE_MISMATCH')
                assert metrics['integrity'] == 0 and 'binlogAt' not in metrics
                assert metrics['offsiteOk'] == 1 and 'secret' not in metrics
                assert metrics['met'] == 1 and metrics['drills'] == 2
                assert metrics['recoverySeconds'] == 40 and metrics['lossSeconds'] == 10
                assert metrics['size0'] == len(body) and metrics['size1'] == 17
            archive.unlink()
            monitor('ARCHIVE_MISMATCH')
            check(restoreVerified=False)
            monitor('RESTORE_NOT_VERIFIED')
        elif scenario in ('native', 'windows-path', 'posix-path'):
            pull()
            assert (destination / name).read_bytes() == body
            assert json.loads((destination / (name + '.json')).read_text()) == entry
            assert not (destination / (name + '.partial')).exists()
            assert commands == ['python3 /opt/repoguard/scripts/scheduled-mysql-backup.py catalog', expected_remote]
            commands.clear(); pull()
            assert commands == ['python3 /opt/repoguard/scripts/scheduled-mysql-backup.py catalog']
            assert (destination / name).read_bytes() == body
        elif scenario == 'integrity':
            download_body = b'x' * len(body)
            rejected('download_checksum_mismatch')
            assert not (destination / name).exists()
            assert not (destination / (name + '.partial')).exists()
            assert not (destination / (name + '.json')).exists()
            download_body = body; pull()
            (destination / name).write_bytes(b'existing copy')
            commands.clear(); rejected('local_archive_mismatch')
            assert (destination / name).read_bytes() == b'existing copy'
            assert commands == ['python3 /opt/repoguard/scripts/scheduled-mysql-backup.py catalog']
        elif scenario == 'unsafe-catalog':
            for invalid in ('../' + name, '/tmp/' + name, 'nested/' + name):
                entries = [{**entry, 'name': invalid}]
                commands.clear(); rejected('invalid_catalog_entry')
                assert commands == ['python3 /opt/repoguard/scripts/scheduled-mysql-backup.py catalog']
            assert not list(destination.iterdir())
        print('CASE PASS: ' + scenario)
        """;
}
