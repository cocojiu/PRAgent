package com.repoguard.agent.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.backup.BackupStatusQuery;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Runs actual product scripts and systemd only on an explicitly enabled, fresh hosted CI runner. */
@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "REPOGUARD_RUN_LINUX_BACKUP_INTEGRATION", matches = "true")
class ScheduledMysqlBackupLinuxIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path ROOT = Path.of("/opt/repoguard");
    private static final Path BACKUPS = ROOT.resolve("backups/scheduled-mysql");
    private static final String IMAGE = "mysql:8.0.46@sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b";
    private static final String MYSQL = "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" exec mysql --protocol=TCP --host=127.0.0.1 --batch --skip-column-names --unbuffered --user=root repoguard_ci_backup --execute=\"$1\"";
    private static final String OWNER = "backup-" + UUID.randomUUID().toString().replace("-", "");
    private static final String UNIT = "repoguard-ci-" + OWNER;
    private static final List<String> CONTAINERS = new ArrayList<>();
    private static final byte[] KEY = new byte[32];
    @TempDir static Path temporary;
    private static Path repository;
    private static String source;
    private static boolean rootClaimed;
    private static boolean unitsInstalled;

    @BeforeAll static void prepare() throws Exception {
        assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
        assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
        assertThat(System.getenv("GITHUB_RUN_ID")).matches("[1-9][0-9]*");
        assertThat(Files.readString(Path.of("/proc/1/comm")).strip()).isEqualTo("systemd");
        repository = Path.of(System.getenv("GITHUB_WORKSPACE")).toRealPath();
        assertThat(repository.resolve("scripts/scheduled-mysql-backup.py")).isRegularFile();
        assertThat(ROOT).doesNotExist();
        checked(List.of("sudo", "-n", "mkdir", "-m", "0755", "--", ROOT.toString()));
        rootClaimed = true;
        Path marker = temporary.resolve("owner"); Files.writeString(marker, OWNER);
        checked(List.of("sudo", "-n", "install", "-m", "0600", "--", marker.toString(), ROOT.resolve(".ci-owner").toString()));
        checked(List.of("sudo", "-n", "install", "-d", "-m", "0700", ROOT.resolve("backups").toString()));
        checked(List.of("sudo", "-n", "install", "-d", "-m", "0755", ROOT.resolve("scripts").toString(), ROOT.resolve("backup-status").toString()));
        for (String name : List.of("scheduled-mysql-backup.py", "backup-prod-mysql.sh", "backup-data-digest.py")) {
            checked(List.of("sudo", "-n", "install", "-m", "0755", "--", repository.resolve("scripts/" + name).toString(), ROOT.resolve("scripts/" + name).toString()));
        }
        new SecureRandom().nextBytes(KEY);
        Path credential = temporary.resolve("credential");
        Files.writeString(credential, HexFormat.of().formatHex(KEY));
        Files.setPosixFilePermissions(credential, PosixFilePermissions.fromString("rw-------"));
        source = container("source");
        sql(source, "CREATE TABLE review_fixture(id INT PRIMARY KEY,note VARCHAR(80)) ENGINE=InnoDB; INSERT INTO review_fixture VALUES (1,'isolated snapshot'),(2,'unicode 临时');");
        String service = Files.readString(repository.resolve("deploy/systemd/repoguard-mysql-backup.service"))
            .replace("LoadCredential=backup-password:/etc/repoguard/backup-password", "LoadCredential=backup-password:" + credential)
            .replace("Environment=REPOGUARD_BACKUP_STATUS_PUBLISH=true", "Environment=REPOGUARD_BACKUP_STATUS_PUBLISH=true\nEnvironment=MYSQL_CONTAINER=" + source);
        Path unit = temporary.resolve(UNIT + ".service"); Files.writeString(unit, service);
        String timer = Files.readString(repository.resolve("deploy/systemd/repoguard-mysql-backup.timer"))
            .replace("Unit=repoguard-mysql-backup.service", "Unit=" + UNIT + ".service");
        Path timerFile = temporary.resolve(UNIT + ".timer"); Files.writeString(timerFile, timer);
        checked(List.of("sudo", "-n", "install", "-m", "0644", "--", unit.toString(), "/run/systemd/system/" + UNIT + ".service"));
        checked(List.of("sudo", "-n", "install", "-m", "0644", "--", timerFile.toString(), "/run/systemd/system/" + UNIT + ".timer"));
        unitsInstalled = true;
        checked(List.of("sudo", "-n", "systemd-analyze", "verify", "/run/systemd/system/" + UNIT + ".service", "/run/systemd/system/" + UNIT + ".timer"));
        checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
    }

    private static void verifyImmutableVersions() throws Exception {
        Path aws = temporary.resolve("aws");
        Files.writeString(aws, """
            #!/usr/bin/env python3
            import sys, os, json, base64, hashlib
            args = sys.argv
            get = lambda key: args[args.index(key) + 1]
            bucket = get('--bucket')
            version = bucket + '+/='
            mode = os.environ['FIXTURE'] if bucket == 'replica' else 'ok'
            if 'get-object-lock-configuration' in args:
                print(json.dumps(dict(ObjectLockConfiguration=dict(ObjectLockEnabled='Enabled'))))
            elif 'put-object' in args:
                print(json.dumps(dict(VersionId='null' if mode == 'missing' else version)))
            elif 'get-object' in args:
                assert '--version-id=' + version in args
                with open(args[-1], 'wb') as target:
                    target.write(b'bad' if mode == 'corrupt' else b'test')
                print(json.dumps(dict(VersionId=version)))
            elif 'head-object' in args:
                assert '--version-id=' + version in args
                digest = hashlib.sha256(b'test')
                print(json.dumps(dict(VersionId='other' if mode == 'wrong' else version,
                    ObjectLockRetainUntilDate='2099-01-01T00:00:00Z', ObjectLockMode='COMPLIANCE',
                    ContentLength=4, ServerSideEncryption='aws:kms',
                    SSEKMSKeyId='arn:aws:kms:us-east-1:123456789012:key/' + bucket,
                    ChecksumSHA256=base64.b64encode(digest.digest()).decode(),
                    Metadata={'repoguard-source-sha256':digest.hexdigest()})))
            else:
                sys.exit(1)
            """);
        Files.setPosixFilePermissions(aws, PosixFilePermissions.fromString("rwx------"));
        Path data = temporary.resolve("repoguard-20261227T010000Z.sql.gz.enc");
        Files.writeString(data, "test");
        String hash = checked(List.of("sha256sum", data.toString())).split(" ")[0];
        String kms = "arn:aws:kms:us-east-1:123456789012:key/";
        for (String mode : List.of("ok", "missing", "wrong", "corrupt")) {
            Result result = command(List.of("bash", repository.resolve("scripts/upload-immutable-backup-object.sh").toString(),
                data.toString(), "repoguard/mysql/2026/12/27/" + data.getFileName(), hash), null, Map.of(
                    "PATH", temporary + ":/usr/bin:/bin", "FIXTURE", mode,
                    "REPOGUARD_BACKUP_REGION", "us-east-1", "REPOGUARD_BACKUP_REPLICA_REGION", "us-east-1",
                    "REPOGUARD_BACKUP_BUCKET", "primary", "REPOGUARD_BACKUP_REPLICA_BUCKET", "replica",
                    "REPOGUARD_BACKUP_KMS_KEY_ID", kms + "primary", "REPOGUARD_BACKUP_REPLICA_KMS_KEY_ID", kms + "replica"),
                Duration.ofSeconds(20));
            String output = new String(result.output(), StandardCharsets.UTF_8);
            if (mode.equals("ok")) {
                assertThat(result.exit()).as(output).isZero();
                assertThat(output).contains("PRIMARY_OBJECT_VERSION_BASE64=cHJpbWFyeSsvPQ==",
                    "REPLICA_OBJECT_VERSION_BASE64=cmVwbGljYSsvPQ==", "IMMUTABLE_REPLICATION_VERIFIED=true");
            } else {
                assertThat(result.exit()).isNotZero();
                assertThat(output).doesNotContain("IMMUTABLE_REPLICATION_VERIFIED=true")
                    .contains(switch (mode) {
                        case "missing" -> "replica_upload_version_missing";
                        case "corrupt" -> "replica_download_digest_mismatch";
                        default -> "replica_immutable_object_verification_failed";
                    });
            }
        }
    }

    @Test void verifiesRealTimerEncryptedRestoreRetentionAndInterruptedStatus() throws Exception {
        verifyImmutableVersions();
        assertThat(property("MemoryMax")).isEqualTo("201326592");
        assertThat(property("TasksMax")).isEqualTo("32");
        assertThat(property("ProtectSystem")).isEqualTo("strict");
        assertThat(property("NoNewPrivileges")).isEqualTo("yes");
        assertThat(property("StartLimitBurst")).isEqualTo("3");
        runBackup();
        JsonNode first = status(); String firstName = first.path("archive").path("name").asText();
        assertThat(firstName).matches("repoguard-[0-9]{8}T[0-9]{6}Z\\.sql\\.gz\\.enc");
        String restore = container("restore");
        restoreArchive(restore, firstName);
        assertThat(sql(restore, "SELECT GROUP_CONCAT(CONCAT(id,':',note) ORDER BY id) FROM review_fixture;")).isEqualTo("1:isolated snapshot,2:unicode 临时");
        sql(source, "INSERT INTO review_fixture VALUES (3,'source after snapshot');");
        assertThat(sql(restore, "SELECT COUNT(*) FROM review_fixture;")).isEqualTo("2");
        assertThat(sql(source, "SELECT COUNT(*) FROM review_fixture;")).isEqualTo("3");
        command(List.of("sudo", "-n", "bash", "-ec",
            "read -r BACKUP_ENCRYPTION_PASSWORD; export BACKUP_ENCRYPTION_PASSWORD; bash \"$1\" \"$2\"",
            "fixture", repository.resolve("scripts/rehearse-offsite-mysql.sh").toString(), BACKUPS.resolve(firstName).toString()),
            (HexFormat.of().formatHex(KEY) + "\n").getBytes(StandardCharsets.US_ASCII), Map.of(), Duration.ofMinutes(3)).successful();
        for (String kind : List.of("offsite", "binlog")) {
            checked(List.of("sudo", "-n", "python3", "-I", "-B", repository.resolve("scripts/record-recovery-check.py").toString(),
                kind, "passed"));
            assertThat(json(List.of("sudo", "-n", "cat", ROOT.resolve("backup-status/" + kind + ".json").toString()))
                .path("passed").asBoolean()).isTrue();
        }
        verifyPointInTimeRestore(restore, firstName);
        JsonNode publicStatus = json(List.of("sudo", "-n", "cat", "--", ROOT.resolve("backup-status/status.json").toString()));
        assertThat(publicStatus.path("state").asText()).isEqualTo("success");
        assertThat(publicStatus.path("archive").has("sha256")).isFalse();
        assertThat(publicStatus.path("archive").has("name")).isFalse();
        var publicRecord = new BackupStatusQuery(JSON, ROOT.resolve("backup-status/status.json").toString(), 30).read();
        assertThat(publicRecord.status()).isEqualTo("SUCCESS_RECORDED");
        assertThat(publicRecord.restoreVerified()).isFalse(); assertThat(publicRecord.archiveIntegrityChecked()).isFalse();
        String readonlyProbe = "test -r /run/repoguard-backup-status/status.json; if (printf invalid > /run/repoguard-backup-status/status.json) 2>/dev/null; then exit 7; fi; test ! -e /opt/repoguard/backups; cat /run/repoguard-backup-status/status.json";
        JsonNode mounted = json(List.of("docker", "run", "--rm", "--network", "none", "--read-only", "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges:true", "--memory", "64m", "--cpus", "0.25", "--label", "com.repoguard.ci.owner=" + OWNER,
            "--volume", ROOT.resolve("backup-status") + ":/run/repoguard-backup-status:ro", "--entrypoint", "sh", IMAGE, "-ec", readonlyProbe));
        assertThat(mounted).isEqualTo(publicStatus);
        assertThat(checked(List.of("sudo", "-n", "stat", "-c", "%a", BACKUPS.toString()))).isEqualTo("700");
        assertThat(checked(List.of("sudo", "-n", "stat", "-c", "%a", BACKUPS.resolve(firstName).toString()))).isEqualTo("600");
        assertThat(checked(List.of("sudo", "-n", "stat", "-c", "%a", BACKUPS.resolve(firstName + ".sha256").toString()))).isEqualTo("600");
        assertThat(checked(List.of("sudo", "-n", "stat", "-c", "%a", BACKUPS.resolve(firstName + ".verified.json").toString()))).isEqualTo("600");
        assertThat(checked(List.of("sudo", "-n", "stat", "-c", "%a", BACKUPS.resolve("status.json").toString()))).isEqualTo("600");
        String timerOverride = "[Timer]\nOnCalendar=\nOnActiveSec=2s\nRandomizedDelaySec=0\nAccuracySec=1ms\n";
        Path override = temporary.resolve("timer.conf"); Files.writeString(override, timerOverride);
        checked(List.of("sudo", "-n", "install", "-d", "-m", "0755", "/run/systemd/system/" + UNIT + ".timer.d"));
        checked(List.of("sudo", "-n", "install", "-m", "0644", "--", override.toString(), "/run/systemd/system/" + UNIT + ".timer.d/fixture.conf"));
        checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
        resetFailed();
        nextSecond(first.path("finishedAtUnix").asLong());
        systemctl("start", UNIT + ".timer");
        try {
            await(() -> { try { JsonNode s = status(); return s.path("state").asText().equals("success") && !s.path("archive").path("name").asText().equals(firstName); } catch (Exception e) { return false; } }, 45);
            assertThat(checked(List.of("systemctl", "show", "--value", "--property=LastTriggerUSecMonotonic", UNIT + ".timer"))).isNotBlank().isNotIn("0", "n/a");
            String probe = Files.readString(repository.resolve("scripts/scheduled-mysql-backup.py"))
                .replace("repoguard_2dmysql_2dbackup_2e", UNIT.replace("-", "_2d") + "_2e");
            await(() -> {
                try {
                    Result result = command(List.of("sudo", "-n", "python3", "-I", "-B", "-", "inspect-host", "--schema", "110"),
                        probe.getBytes(StandardCharsets.UTF_8), Map.of(), Duration.ofSeconds(10));
                    return new String(result.output(), StandardCharsets.UTF_8).contains("backup_timerRun=MATCHED");
                } catch (Exception e) { return false; }
            }, 20);
        } finally { systemctl("stop", UNIT + ".timer"); }
        for (int count = 2; count < 8; count++) runBackup();
        assertThat(catalog().size()).isEqualTo(7);
        assertThat(catalog().findValuesAsText("name")).doesNotContain(firstName);
        assertThat(status().path("retained").asInt()).isEqualTo(7);
        verifyPersistentCatchup();
        JsonNode retained = catalog(); assertThat(retained.size()).isEqualTo(7);
        Path budgetFile = BACKUPS.resolve(".ci-budget-" + OWNER);
        checked(List.of("sudo", "-n", "test", "!", "-e", budgetFile.toString()));
        checked(List.of("sudo", "-n", "truncate", "--size=2147483648", "--", budgetFile.toString()));
        try {
            resetFailed();
            assertThat(command(List.of("sudo", "-n", "systemctl", "start", UNIT + ".service"), null, Map.of(), Duration.ofSeconds(30)).exit()).isNotZero();
            assertThat(status().path("reason").asText()).isEqualTo("backup_storage_budget_exhausted");
            assertThat(catalog()).isEqualTo(retained);
        } finally {
            systemctl("stop", UNIT + ".service");
            checked(List.of("sudo", "-n", "rm", "--", budgetFile.toString()));
        }
        String archiveName = retained.get(0).path("name").asText();
        Path archive = BACKUPS.resolve(archiveName);
        byte[] original = command(List.of("sudo", "-n", "cat", "--", archive.toString()), null, Map.of(), Duration.ofSeconds(10)).successful();
        byte[] corrupt = original.clone(); corrupt[corrupt.length - 1] ^= 1;
        overwrite(archive, corrupt);
        verifyRestartLimit();
        overwrite(archive, original);
        assertThat(catalog().size()).isEqualTo(7);
        interruptWhileMysqlIsLocked();
        assertThat(status().path("state").asText()).isEqualTo("failed");
        assertThat(status().path("reason").asText()).isEqualTo("service_interrupted");
        assertThat(catalog().size()).isEqualTo(7);
        runBackup(); assertThat(status().path("state").asText()).isEqualTo("success");
        assertThat(catalog().size()).isEqualTo(7);
        inspectBackupHost(false);
        verifyDeploymentRehearsal();
        verifyManualOperations();
        verifyLegacyUsageRestore(restore);
    }

    private static void verifyPointInTimeRestore(String restore, String archiveName) throws Exception {
        sql(source, "FLUSH BINARY LOGS; INSERT INTO review_fixture VALUES (4,'before cutoff');");
        nextSecond(Instant.now().getEpochSecond());
        String cutoff = sql(source, "SELECT UTC_TIMESTAMP()");
        sql(source, "INSERT INTO review_fixture VALUES (5,'excluded');");
        byte[] password = (HexFormat.of().formatHex(KEY) + "\n").getBytes(StandardCharsets.US_ASCII);
        Path scripts = repository.resolve("scripts");
        String archiver = scripts.resolve("archive-prod-mysql-binlogs.sh").toString();
        String receipt = new String(command(List.of("sudo", "-n", "env", "MYSQL_CONTAINER=" + source, "bash",
            archiver, "--password-stdin"), password, Map.of(), Duration.ofMinutes(2)).successful(), StandardCharsets.UTF_8);
        String end = receipt.lines().filter(s -> s.startsWith("BINLOG_LAST_FILE=")).findFirst().orElseThrow().split("=")[1];
        String hash = receipt.lines().filter(s -> s.startsWith("BINLOG_ARCHIVE_SHA256=")).findFirst().orElseThrow().split("=")[1];
        String retry = new String(command(List.of("sudo", "-n", "env", "MYSQL_CONTAINER=unreachable-fixture",
            "bash", archiver, "--password-stdin"), password, Map.of(), Duration.ofSeconds(15)).successful(), StandardCharsets.UTF_8);
        assertThat(retry).contains("BINLOG_REUSED=true", "BINLOG_ARCHIVE_SHA256=" + hash, "BINLOG_LAST_FILE=" + end);
        List<String> ack = List.of("sudo", "-n", "bash", archiver, "--ack", end, hash);
        assertThat(command(List.of("sudo", "-n", "bash", archiver, "--ack", end, "0".repeat(64)),
            null, Map.of(), Duration.ofSeconds(10)).exit()).isNotZero();
        assertThat(checked(ack)).contains("BINLOG_ACKNOWLEDGED=" + end);
        assertThat(command(ack, null, Map.of(), Duration.ofSeconds(10)).exit()).isNotZero();
        String gap = Files.readString(Path.of(archiver));
        String selection = gap.substring(gap.indexOf("active_binlog="), gap.indexOf("temporary_dir="));
        String fixture = "set -eu; fail() { echo \"$1\"; exit 1; }; validate_binlog_name() { return 0; }; "
            + "last_offsite=mysql-bin.000010; binlogs=(mysql-bin.000013 mysql-bin.000014); " + selection;
        Result missing = command(List.of("bash", "-c", fixture), null, Map.of(), Duration.ofSeconds(5));
        assertThat(missing.exit()).isNotZero();
        assertThat(new String(missing.output(), StandardCharsets.UTF_8)).contains("binlog_sequence_gap");

        // Exercise the host mysqlbinlog invocation used by operators on a disposable Ubuntu runner.
        assertThat(checked(List.of("mysqlbinlog", "--no-defaults", "--version"))).contains("8.0.");
        List<String> args = new ArrayList<>(List.of("sudo", "-n", "env", "TARGET_CONTAINER=" + restore,
            "FULL_BACKUP_PATH=" + BACKUPS.resolve(archiveName), "STOP_DATETIME_UTC=2099-01-01 00:00:00",
            "BINLOG_ARCHIVE_DIRECTORY=/opt/repoguard/backups/mysql-binlog", "bash",
            scripts.resolve("restore-prod-mysql-pitr.sh").toString(), "--password-stdin"));
        sql(restore, "DELETE FROM review_fixture");
        Result future = command(args, password, Map.of(), Duration.ofMinutes(2));
        assertThat(future.exit()).isNotZero();
        assertThat(new String(future.output(), StandardCharsets.UTF_8))
            .contains("ERROR=binlog_cutoff_not_covered").doesNotContain("PITR_RESTORED=true");
        assertThat(sql(restore, "SELECT COUNT(*) FROM review_fixture")).isEqualTo("0");
        args.set(args.indexOf("STOP_DATETIME_UTC=2099-01-01 00:00:00"), "STOP_DATETIME_UTC=" + cutoff);
        Result replay = command(args, password, Map.of(), Duration.ofMinutes(2));
        String output = new String(replay.output(), StandardCharsets.UTF_8);
        assertThat(replay.exit()).as("PITR %s", output.lines().filter(s -> s.matches("ERROR=[a-z_]+")).toList()).isZero();
        assertThat(output).contains("PITR_RESTORED=true");
        assertThat(sql(restore, "SELECT GROUP_CONCAT(id ORDER BY id) FROM review_fixture")).isEqualTo("1,2,3,4");
        System.out.println("PITR rejected uncovered cutoff before writes and replayed two logs to the exact boundary.");
    }

    private static void restoreArchive(String restore, String archiveName) throws Exception {
        byte[] compressed = command(List.of("sudo", "-n", "openssl", "enc", "-d", "-aes-256-cbc", "-pbkdf2", "-iter", "200000", "-md", "sha256", "-pass", "stdin", "-in", BACKUPS.resolve(archiveName).toString()),
            (HexFormat.of().formatHex(KEY) + "\n").getBytes(StandardCharsets.US_ASCII), Map.of(), Duration.ofSeconds(30)).successful();
        byte[] dump;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            dump = gzip.readNBytes(1024 * 1024 + 1); assertThat(dump.length).isLessThanOrEqualTo(1024 * 1024);
        }
        var importArgs = List.of("docker", "exec", "-i", restore, "sh", "-c", "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" exec mysql --user=root --binary-mode=1");
        command(importArgs, dump, Map.of(), Duration.ofSeconds(30)).successful();
    }

    private static void verifyLegacyUsageRestore(String restore) throws Exception {
        // Synthetic inputs for both legacy backfills in the original migration. No model calls.
        sql(source, """
            CREATE TABLE tenant(id BIGINT PRIMARY KEY);
            INSERT INTO tenant VALUES (1);
            CREATE TABLE review_execution_attempt(
                id BIGINT PRIMARY KEY, tenant_id BIGINT, task_id BIGINT, input_fingerprint CHAR(64),
                prompt_tokens INT, completion_tokens INT, total_tokens INT, estimated_cost DECIMAL(19,8),
                cost_snapshot_json JSON, started_at DATETIME(6), finished_at DATETIME(6));
            INSERT INTO review_execution_attempt VALUES
                (1,1,1,REPEAT('a',64),1,2,3,1.25000000,JSON_OBJECT('currency','CNY'),'2025-01-01',NULL);
            CREATE TABLE review_task(
                id BIGINT PRIMARY KEY, tenant_id BIGINT, llm_prompt_tokens INT, llm_completion_tokens INT,
                llm_total_tokens INT, llm_estimated_cost DECIMAL(12,6), llm_cost_snapshot_json JSON,
                started_at DATETIME(6), created_at DATETIME(6), finished_at DATETIME(6));
            INSERT INTO review_task VALUES
                (2,1,1,2,3,0.500000,JSON_OBJECT('currency','CNY'),NULL,'2025-01-01',NULL);
            """);
        sql(source, Files.readString(repository.resolve(
            "repoguard-backend/src/main/resources/db/migration/V105__durable_llm_usage_budget.sql")));
        runBackup();
        restoreArchive(restore, status().path("archive").path("name").asText());

        String legacy = " FROM llm_usage_call WHERE operation IN ('legacy_attempt','legacy_task') ORDER BY operation";
        String cost = "JSON_EXTRACT(usage_json,'$.legacyEstimatedCost')";
        String controls = "SELECT accounted_cost, pricing_json, JSON_REMOVE(usage_json,'$.legacyEstimatedCost'), "
            + "started_at, settled_at" + legacy;
        assertThat(sql(restore, controls)).isEqualTo(sql(source, controls));
        String types = "SELECT JSON_TYPE(" + cost + ")" + legacy;
        assertThat(sql(source, types)).isEqualTo("DECIMAL\nDECIMAL");
        assertThat(sql(restore, types)).isEqualTo("DOUBLE\nDOUBLE");
        String values = "SELECT CAST(JSON_UNQUOTE(" + cost + ") AS DECIMAL(22,8))" + legacy;
        assertThat(sql(source, values)).isEqualTo("1.25000000\n0.50000000");
        assertThat(sql(restore, values)).isEqualTo(sql(source, values));
        String serialized = "SELECT JSON_UNQUOTE(" + cost + ")" + legacy;
        assertThat(sql(restore, serialized)).isNotEqualTo(sql(source, serialized));

        Result accepted = rehearseUsage();
        assertThat(accepted.exit()).as("Equivalent legacy costs must survive the restore").isZero();
        assertThat(status().path("restoreVerified").asBoolean()).isTrue();
        assertThat(status().path("rehearsedSchema").asInt()).isEqualTo(110);

        // This decimal loses significant digits when imported as a JSON double.
        sql(source, """
            UPDATE llm_usage_call SET usage_json = JSON_SET(usage_json, '$.legacyEstimatedCost',
                CAST('99999999999.12345678' AS DECIMAL(19,8))) WHERE operation = 'legacy_attempt'
            """);
        Result rejected = rehearseUsage();
        assertThat(rejected.exit()).isNotZero();
        JsonNode failed = status();
        assertThat(failed.path("detail").asText()).isEqualTo("restored_snapshot_data_mismatch");
        // The isolated fixture has flyway_schema_history first and llm_usage_call second.
        assertThat(failed.path("tables").asText()).isEqualTo("2");
        assertThat(failed.path("restoreVerified").asBoolean()).isFalse();
        System.out.println("V105 restore accepted equivalent decimal text and rejected precision loss.");
    }

    private static Result rehearseUsage() throws Exception {
        nextSecond(status().path("finishedAtUnix").asLong());
        return command(List.of("sudo", "-n", "env", "MYSQL_CONTAINER=" + source,
            "CREDENTIALS_DIRECTORY=" + ROOT.resolve("fixture-credentials"), "REPOGUARD_BACKUP_REHEARSAL=true",
            "MIGRATION_DIR=" + ROOT.resolve("migration-rehearsal"), "python3", "-B",
            ROOT.resolve("scripts/scheduled-mysql-backup.py").toString(), "run"), null, Map.of(), Duration.ofMinutes(4));
    }

    private static String inspectBackupHost(boolean managed) throws Exception {
        byte[] program = Files.readAllBytes(repository.resolve("scripts/scheduled-mysql-backup.py"));
        JsonNode before = status();
        Result check = command(List.of("sudo", "-n", "python3", "-I", "-B", "-", "inspect-host", "--schema", "110"),
            program, Map.of(), Duration.ofSeconds(30));
        String output = new String(check.output(), StandardCharsets.UTF_8);
        assertThat(check.exit()).isEqualTo(managed ? 0 : 2);
        assertThat(output).contains("backup_record=SUCCESS_RECORDED", "backup_archive=VERIFIED",
            "backup_inventory=OK", "backup_unverifiedAllocatedBytes=", "backup_budgetRemainingBytes=",
            "backup_retained=7", managed ? "backup_service=managed" : "backup_service=missing",
            managed ? "backup_snapshot=READY" : "backup_snapshot=NOT_READY");
        assertThat(output).doesNotContain(before.path("archive").path("name").asText(),
            before.path("archive").path("sha256").asText(), ROOT.toString());
        assertThat(status()).isEqualTo(before);
        return output;
    }

    private static void verifyManualOperations() throws Exception {
        // This suite runs only on a disposable GitHub-hosted VM. Use its isolated database and fixture SQL.
        Path bundle = Files.createDirectory(temporary.resolve("operations"));
        Path migrations = Files.createDirectories(bundle.resolve("repoguard-backend/src/main/resources/db/migration"));
        Files.copy(temporary.resolve("V110__fixture.sql"), migrations.resolve("V110__fixture.sql"));
        Files.createSymbolicLink(bundle.resolve("scripts"), repository.resolve("scripts"));
        Files.createSymbolicLink(bundle.resolve("deploy"), repository.resolve("deploy"));
        Path credentials = ROOT.resolve("fixture-credentials");
        checked(List.of("sudo", "-n", "install", "-D", "-m", "0600", temporary.resolve("credential").toString(),
            credentials.resolve("backup-password").toString()));
        String operation = Files.readString(repository.resolve("scripts/backup-operations.sh"))
            .replace("/etc/repoguard", credentials.toString()).replace("repoguard-mysql)", source + ")");
        Files.writeString(bundle.resolve("operations.sh"), operation);
        for (String unit : List.of("repoguard-mysql-backup", "repoguard-backup-monitor")) {
            for (String extension : List.of(".timer", ".service")) {
                Result load = command(List.of("systemctl", "show", "-p", "LoadState", "--value", unit + extension),
                    null, Map.of(), Duration.ofSeconds(10));
                assertThat(new String(load.output(), StandardCharsets.UTF_8).strip()).isEqualTo("not-found");
            }
        }
        String run = "cd \"$1\" && export MYSQL_CONTAINER=\"$2\" && bash operations.sh install-and-verify 110 "
            + "&& bash operations.sh status 110";
        List<String> install = List.of("sudo", "-n", "bash", "-ec", run, "bash", bundle.toString(), source);
        String managed = ROOT.resolve("backup-operations").toString();
        checked(List.of("sudo", "-n", "mkdir", "-m", "0770", "--", managed));
        Result unsafe = command(install, null, Map.of(), Duration.ofSeconds(15));
        assertThat(unsafe.exit()).isNotZero();
        assertThat(new String(unsafe.output(), StandardCharsets.UTF_8).strip().equals("backup_operations=unsafe_directory"))
            .as("Group-writable installation directories must be rejected").isTrue();
        checked(List.of("sudo", "-n", "chmod", "0700", "--", managed));
        try {
            nextSecond(status().path("finishedAtUnix").asLong());
            Result execution = command(install, null, Map.of(), Duration.ofMinutes(4));
            String output = new String(execution.output(), StandardCharsets.UTF_8);
            String diagnostic = output.lines()
                .filter(line -> line.matches("backup_[a-z_]+=[A-Za-z0-9_]+|repoguard-[a-z-]+[.]timer=[a-z_]+"))
                .collect(java.util.stream.Collectors.joining(", "));
            assertThat(execution.exit()).as("Isolated backup operations (%s)", diagnostic).isZero();
            assertThat(output).contains("repoguard-mysql-backup.timer=enabled_active",
                "repoguard-backup-monitor.timer=enabled_active", "backup_release_check=READY");
            inspectBackupHost(true);
            verifyLegacyUpgrade(bundle, operation);
        } finally {
            command(List.of("sudo", "-n", "systemctl", "disable", "--now", "repoguard-mysql-backup.timer",
                "repoguard-backup-monitor.timer"), null, Map.of(), Duration.ofSeconds(30));
        }
    }

    private static void verifyLegacyUpgrade(Path bundle, String operation) throws Exception {
        String prepare = """
            cd "$1"
            systemctl disable --now repoguard-backup-monitor.timer
            systemctl stop repoguard-mysql-backup.timer
            rm -- /etc/systemd/system/repoguard-backup-monitor.{timer,service}
            unlink /opt/repoguard/backup-operations/current
            install -m 0644 deploy/systemd/repoguard-mysql-backup.{service,timer} /etc/systemd/system/
            systemctl daemon-reload
            systemctl start repoguard-mysql-backup.timer
            """;
        checked(List.of("sudo", "-n", "bash", "-ec", prepare, "bash", bundle.toString()));
        String run = "cd \"$1\" && export MYSQL_CONTAINER=\"$2\" && bash \"$3\" upgrade-legacy 110";
        Path fixture = bundle.resolve("repoguard-backend/src/main/resources/db/migration/V110__fixture.sql");
        String original = Files.readString(fixture);
        Files.writeString(fixture, "INVALID private_fixture_value;");
        nextSecond(status().path("finishedAtUnix").asLong());
        Result invalid = command(List.of("sudo", "-n", "bash", "-ec", run, "bash", bundle.toString(), source,
            "operations.sh"), null, Map.of(), Duration.ofMinutes(4));
        assertThat(invalid.exit()).isNotZero();
        assertThat(new String(invalid.output(), StandardCharsets.UTF_8))
            .contains("backup_stage=migration", "backup_migration=110", "backup_operations=legacy_timer_restored")
            .doesNotContain("private_fixture_value");
        assertThat(status().path("stage").asText()).isEqualTo("migration");
        assertThat(catalog().size()).isEqualTo(7);
        Files.writeString(fixture, original);
        Files.writeString(bundle.resolve("failure.sh"), operation.replace("\ninspect\n", "\nexit 73\n"));
        nextSecond(status().path("finishedAtUnix").asLong());
        Result failure = command(List.of("sudo", "-n", "bash", "-ec", run, "bash", bundle.toString(), source,
            "failure.sh"), null, Map.of(), Duration.ofMinutes(4));
        String output = new String(failure.output(), StandardCharsets.UTF_8);
        assertThat(failure.exit()).as("Legacy rollback %s", output.lines()
            .filter(line -> line.matches("backup_[a-z_]+=[A-Za-z0-9_]+")).toList()).isEqualTo(73);
        assertThat(output).contains("backup_operations=legacy_timer_restored", "backup_operations=unverified_pair_preserved");
        checked(List.of("sudo", "-n", "bash", "-ec", """
            cd "$1"
            systemctl is-active --quiet repoguard-mysql-backup.timer
            test ! -L /opt/repoguard/backup-operations/current
            for suffix in timer service; do
                test ! -e "/etc/systemd/system/repoguard-backup-monitor.$suffix"
                cmp "deploy/systemd/repoguard-mysql-backup.$suffix" "/etc/systemd/system/repoguard-mysql-backup.$suffix"
            done
            """, "bash", bundle.toString()));
        var originals = catalog().findValuesAsText("name");
        assertThat(originals).hasSize(7);
        nextSecond(status().path("finishedAtUnix").asLong());
        assertThat(checked(List.of("sudo", "-n", "bash", "-ec", run, "bash", bundle.toString(), source,
            "operations.sh"))).contains("backup_release_check=READY");
        String saved = checked(List.of("sudo", "-n", "bash", "-ec", """
            cd /opt/repoguard/backup-operations/current/previous/unverified
            sha256sum --check --status -- *.sha256
            for archive in *.sql.gz.enc; do test ! -e "$archive.verified.json"; done
            cd ../archives
            sha256sum --check --status -- *.sha256
            for archive in *.sql.gz.enc; do test -f "$archive.verified.json"; done
            printf '%s\\n' *.sql.gz.enc
            """));
        assertThat(saved.lines().toList()).containsExactlyInAnyOrderElementsOf(originals);
        checked(List.of("sudo", "-n", "cmp", temporary.resolve("credential").toString(),
            ROOT.resolve("fixture-credentials/backup-password").toString()));
        assertThat(inspectBackupHost(true).lines().toList())
            .contains("backup_unverifiedPairs=1", "backup_unverifiedSharedFiles=2",
                "backup_unverifiedHistoryOnlyBytes=0", "backup_unverifiedExternalFiles=0");
    }

    private static void verifyDeploymentRehearsal() throws Exception {
        String script = ROOT.resolve("scripts/scheduled-mysql-backup.py").toString();
        List<String> gate = List.of("sudo", "-n", "python3", script, "check-release", "--schema", "110");
        assertThat(command(gate, null, Map.of(), Duration.ofSeconds(10)).exit()).isEqualTo(2);
        sql(source, "CREATE TABLE flyway_schema_history(version VARCHAR(20), success INT); "
            + "INSERT INTO flyway_schema_history VALUES ('109',1);");
        Path migration = temporary.resolve("V110__fixture.sql");
        Files.writeString(migration, "CREATE TABLE rehearsal_only(id INT PRIMARY KEY);");
        Path directory = ROOT.resolve("migration-rehearsal");
        checked(List.of("sudo", "-n", "install", "-d", "-m", "0700", directory.toString()));
        checked(List.of("sudo", "-n", "install", "-m", "0600", migration.toString(), directory.toString()));
        Path override = temporary.resolve("rehearsal.conf");
        Files.writeString(override, "[Service]\nEnvironment=REPOGUARD_BACKUP_REHEARSAL=true\nEnvironment=MIGRATION_DIR=" + directory + "\n");
        String target = "/run/systemd/system/" + UNIT + ".service.d/rehearsal.conf";
        checked(List.of("sudo", "-n", "install", "-D", "-m", "0644", override.toString(), target));
        try {
            checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
            runBackup();
            assertThat(checked(gate)).isEqualTo("backup_release_check=READY");
            assertThat(status().path("rehearsedSchema").asInt()).isEqualTo(110);
            assertThat(sql(source, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                + "AND table_name='rehearsal_only';")).isEqualTo("0");
            assertThat(new BackupStatusQuery(JSON, ROOT.resolve("backup-status/status.json").toString(), 30)
                .read().restoreVerified()).isTrue();
        } finally {
            checked(List.of("sudo", "-n", "rm", "--", target));
            checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
        }
    }

    private static void verifyRestartLimit() throws Exception {
        assertThat(property("Restart")).isEqualTo("on-failure");
        String originalDelay = property("RestartUSec");
        assertThat(originalDelay).isEqualTo("15min");
        Path override = temporary.resolve("retry-fixture.conf");
        Files.writeString(override, "[Service]\nRestartSec=1s\n");
        String target = "/run/systemd/system/" + UNIT + ".service.d/retry-fixture.conf";
        checked(List.of("sudo", "-n", "install", "-d", "-m", "0755", "/run/systemd/system/" + UNIT + ".service.d"));
        checked(List.of("sudo", "-n", "install", "-m", "0644", "--", override.toString(), target));
        checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
        try {
            resetFailed();
            systemctl("start", "--no-block", UNIT + ".service");
            await(() -> {
                try { return property("ActiveState").equals("failed") && hasStartLimitEvent(); }
                catch (Exception e) { return false; }
            }, 30);
            assertThat(property("MainPID")).isEqualTo("0");
            assertThat(property("Result")).isIn("start-limit-hit", "exit-code");
            assertThat(property("ExecMainStatus")).isEqualTo("1");
            assertThat(Integer.parseInt(property("NRestarts"))).isEqualTo(3);
            assertThat(status().path("reason").asText()).isEqualTo("archive_checksum_mismatch");
        } catch (Exception | AssertionError error) {
            reportFixtureFailure(); throw error;
        } finally {
            command(List.of("sudo", "-n", "systemctl", "stop", UNIT + ".service"), null, Map.of(), Duration.ofSeconds(30));
            assertThat(property("MainPID")).isEqualTo("0");
            checked(List.of("sudo", "-n", "rm", "-f", "--", target));
            checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
            assertThat(property("RestartUSec")).isEqualTo(originalDelay);
        }
    }

    private static boolean hasStartLimitEvent() throws Exception {
        Result journal = command(List.of("sudo", "-n", "journalctl", "--unit=" + UNIT + ".service", "--no-pager", "--output=json", "--lines=60"),
            null, Map.of(), Duration.ofSeconds(5));
        String records = new String(journal.successful(), StandardCharsets.UTF_8);
        for (String line : records.lines().filter(value -> !value.isBlank()).toList()) {
            JsonNode record = JSON.readTree(line);
            if (record.path("_PID").asText().equals("1")
                && record.path("MESSAGE").asText().equals(UNIT + ".service: Start request repeated too quickly.")) return true;
        }
        return false;
    }

    private static void verifyPersistentCatchup() throws Exception {
        String before = status().path("archive").path("name").asText();
        Instant scheduled = Instant.now().plusSeconds(8);
        String calendar = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC).format(scheduled);
        String configuration = "[Timer]\nOnCalendar=\nOnActiveSec=\nOnCalendar=" + calendar + "\nRandomizedDelaySec=0\nAccuracySec=1ms\n";
        Path override = temporary.resolve("catchup.conf"); Files.writeString(override, configuration);
        checked(List.of("sudo", "-n", "install", "-m", "0644", "--", override.toString(), "/run/systemd/system/" + UNIT + ".timer.d/fixture.conf"));
        checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
        resetFailed();
        systemctl("start", UNIT + ".timer"); systemctl("stop", UNIT + ".timer");
        assertThat(Instant.now().getEpochSecond()).isLessThan(scheduled.getEpochSecond());
        await(() -> Instant.now().getEpochSecond() > scheduled.getEpochSecond(), 12);
        systemctl("start", UNIT + ".timer");
        try {
            await(() -> { try { JsonNode s = status(); return s.path("state").asText().equals("success") && !s.path("archive").path("name").asText().equals(before); } catch (Exception e) { return false; } }, 45);
        } finally { systemctl("stop", UNIT + ".timer"); }
    }

    private static void interruptWhileMysqlIsLocked() throws Exception {
        var lock = new ProcessBuilder(mysqlArgs(source, "LOCK TABLES review_fixture WRITE; SELECT CONCAT('HELD:',CONNECTION_ID()); DO SLEEP(120);"))
            .redirectErrorStream(true).start();
        String connection = null;
        var reader = new BufferedReader(new InputStreamReader(lock.getInputStream(), StandardCharsets.UTF_8));
        try {
            var line = CompletableFuture.supplyAsync(() -> { try { return reader.readLine(); } catch (Exception e) { throw new IllegalStateException(e); } });
            String held = line.get(10, TimeUnit.SECONDS); assertThat(held).matches("HELD:[1-9][0-9]*"); connection = held.substring(5);
            resetFailed();
            long before = status().path("startedAtUnix").asLong(); nextSecond(before);
            systemctl("start", "--no-block", UNIT + ".service");
            await(() -> { try { JsonNode s = status(); return s.path("state").asText().equals("running") && s.path("startedAtUnix").asLong() > before; } catch (Exception e) { return false; } }, 15);
            assertThat(Long.parseLong(property("MainPID"))).isPositive();
            assertThat(Long.parseLong(property("MemoryCurrent"))).isPositive().isLessThanOrEqualTo(192L * 1024 * 1024);
            systemctl("kill", "--kill-whom=main", "--signal=SIGKILL", UNIT + ".service");
            await(() -> { try { return status().path("reason").asText().equals("service_interrupted"); } catch (Exception e) { return false; } }, 15);
        } finally {
            try { if (connection != null) sql(source, "KILL " + connection + ";"); }
            finally {
                lock.destroyForcibly(); lock.waitFor(10, TimeUnit.SECONDS); reader.close();
                systemctl("stop", UNIT + ".service");
            }
        }
    }

    private static void runBackup() throws Exception {
        if (command(List.of("sudo", "-n", "test", "-f", BACKUPS.resolve("status.json").toString()), null, Map.of(), Duration.ofSeconds(5)).exit() == 0) nextSecond(status().path("finishedAtUnix").asLong());
        resetFailed();
        Result started = command(List.of("sudo", "-n", "systemctl", "start", UNIT + ".service"), null, Map.of(), Duration.ofMinutes(3));
        if (started.exit() != 0) reportFixtureFailure();
        started.successful();
        assertThat(status().path("state").asText()).isEqualTo("success");
    }
    private static void reportFixtureFailure() {
        try {
            System.out.println("Isolated backup unit: Result=" + property("Result") + ", ExecMainStatus=" + property("ExecMainStatus"));
            Result journal = command(List.of("sudo", "-n", "journalctl", "--unit=" + UNIT + ".service", "--no-pager", "--output=cat", "--lines=30"), null, Map.of(), Duration.ofSeconds(10));
            String diagnostic = new String(journal.output(), StandardCharsets.UTF_8)
                .replace(HexFormat.of().formatHex(KEY), "[masked]").replaceAll("[a-fA-F0-9]{32,}", "[masked]");
            System.out.println("Isolated fixture journal: " + diagnostic.substring(0, Math.min(4096, diagnostic.length())));
        } catch (Exception ignored) { System.out.println("Isolated fixture diagnostics unavailable"); }
    }
    private static void nextSecond(long timestamp) throws Exception {
        await(() -> System.currentTimeMillis() / 1000 > timestamp, 3);
    }
    private static String container(String role) throws Exception {
        String name = (role.equals("restore") ? "repoguard-mysql-pitr-" : "repoguard-ci-") + OWNER + "-" + role;
        String password = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        List<String> args = List.of("docker", "run", "--detach", "--name", name, "--label", "com.repoguard.ci.owner=" + OWNER,
            "--network", "none", "--memory", "512m", "--memory-swap", "512m", "--cpus", "0.50", "--restart", "no",
            "--env", "MYSQL_ROOT_PASSWORD", "--env", "MYSQL_DATABASE=repoguard_ci_backup",
            "--health-cmd", "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql --protocol=TCP --host=127.0.0.1 --user=root --database=repoguard_ci_backup --execute='SELECT 1' >/dev/null", "--health-interval", "1s", "--health-timeout", "3s", "--health-retries", "90",
            IMAGE, "--log-bin=mysql-bin", "--innodb-buffer-pool-size=64M", "--max-connections=16", "--performance-schema=OFF");
        checked(args, Map.of("MYSQL_ROOT_PASSWORD", password)); CONTAINERS.add(name);
        await(() -> { try { return checked(List.of("docker", "inspect", "--format", "{{.State.Health.Status}}", name)).equals("healthy"); } catch (Exception e) { return false; } }, 120);
        assertThat(sql(name, "SELECT 1;")).isEqualTo("1");
        assertThat(checked(List.of("docker", "inspect", "--format", "{{.HostConfig.NetworkMode}}", name))).isEqualTo("none");
        return name;
    }
    private static List<String> mysqlArgs(String container, String sql) {
        return List.of("docker", "exec", container, "sh", "-c", MYSQL, "sh", sql);
    }
    private static String sql(String container, String sql) throws Exception { return checked(mysqlArgs(container, sql)); }
    private static JsonNode status() throws Exception { return json(List.of("sudo", "-n", "cat", "--", BACKUPS.resolve("status.json").toString())); }
    private static JsonNode catalog() throws Exception { return json(List.of("sudo", "-n", "python3", ROOT.resolve("scripts/scheduled-mysql-backup.py").toString(), "catalog")); }
    private static JsonNode json(List<String> args) throws Exception { return JSON.readTree(checked(args)); }
    private static String property(String name) throws Exception { return checked(List.of("systemctl", "show", "--value", "--property=" + name, UNIT + ".service")); }
    private static void overwrite(Path target, byte[] bytes) throws Exception {
        Path sourceFile = temporary.resolve("replacement"); Files.write(sourceFile, bytes);
        checked(List.of("sudo", "-n", "install", "-m", "0600", "--", sourceFile.toString(), target.toString()));
    }
    private static void systemctl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("sudo", "-n", "systemctl")); command.addAll(List.of(args)); checked(command);
    }
    private static void resetFailed() throws Exception {
        await(() -> {
            try {
                return List.of("inactive", "failed").contains(property("ActiveState")) && property("MainPID").equals("0");
            } catch (Exception e) { return false; }
        }, 15);
        Result reset = command(List.of("sudo", "-n", "systemctl", "reset-failed", UNIT + ".service"), null, Map.of(), Duration.ofSeconds(10));
        if (reset.exit() == 0) return;
        // systemd may garbage-collect an inactive unit before reset-failed can address it.
        String response = new String(reset.output(), StandardCharsets.UTF_8).strip();
        assertThat(response).contains("Unit " + UNIT + ".service not loaded.");
        assertThat(property("LoadState")).isEqualTo("loaded");
        assertThat(property("ActiveState")).isEqualTo("inactive");
        assertThat(property("MainPID")).isEqualTo("0");
    }
    private static String checked(List<String> args) throws Exception { return checked(args, Map.of()); }
    private static String checked(List<String> args, Map<String, String> env) throws Exception {
        return new String(command(args, null, env, Duration.ofMinutes(3)).successful(), StandardCharsets.UTF_8).strip();
    }
    private record Result(int exit, byte[] output) {
        byte[] successful() { assertThat(exit).as("Isolated command completed successfully; command output intentionally omitted").isZero(); return output; }
    }
    private static Result command(List<String> args, byte[] input, Map<String, String> env, Duration timeout) throws Exception {
        var builder = new ProcessBuilder(args).redirectErrorStream(true); builder.environment().putAll(env);
        var process = builder.start();
        var output = CompletableFuture.supplyAsync(() -> {
            try { byte[] bytes = process.getInputStream().readNBytes(1024 * 1024 + 1); if (bytes.length > 1024 * 1024) throw new IllegalStateException("Isolated command output budget exceeded"); return bytes; }
            catch (Exception e) { throw new IllegalStateException("Isolated command output unavailable", e); }
        });
        try {
            if (input != null) process.getOutputStream().write(input); process.getOutputStream().close();
            assertThat(process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)).as("Isolated command deadline").isTrue();
            return new Result(process.exitValue(), output.get(10, TimeUnit.SECONDS));
        } finally { process.descendants().forEach(ProcessHandle::destroyForcibly); if (process.isAlive()) process.destroyForcibly(); }
    }
    private static void await(BooleanSupplier condition, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) { if (System.nanoTime() >= deadline) throw new AssertionError("Isolated fixture deadline"); Thread.sleep(50); }
    }

    @AfterAll static void close() throws Exception {
        try {
            if (unitsInstalled) {
                // A failed ExecStopPost may make stop return nonzero even after all processes exit.
                command(List.of("sudo", "-n", "systemctl", "stop", UNIT + ".timer", UNIT + ".service"), null, Map.of(), Duration.ofSeconds(30));
                assertThat(property("MainPID")).isEqualTo("0");
                assertThat(property("ActiveState")).isIn("inactive", "failed");
                resetFailed();
                checked(List.of("sudo", "-n", "rm", "-f", "--", "/run/systemd/system/" + UNIT + ".service", "/run/systemd/system/" + UNIT + ".timer", "/run/systemd/system/" + UNIT + ".timer.d/fixture.conf", "/run/systemd/system/" + UNIT + ".service.d/retry-fixture.conf"));
                checked(List.of("sudo", "-n", "systemctl", "daemon-reload"));
            }
        } finally {
            try {
                for (String container : CONTAINERS) {
                    String identity = checked(List.of("docker", "inspect", "--format", "{{.Id}} {{index .Config.Labels \"com.repoguard.ci.owner\"}}", container));
                    String[] parts = identity.split(" ", 2);
                    assertThat(parts).hasSize(2); assertThat(parts[0]).matches("[a-f0-9]{64}"); assertThat(parts[1]).isEqualTo(OWNER);
                    checked(List.of("docker", "rm", "--force", "--volumes", parts[0]));
                }
                if (rootClaimed) assertThat(checked(List.of("sudo", "-n", "cat", "--", ROOT.resolve(".ci-owner").toString()))).isEqualTo(OWNER);
            } finally { java.util.Arrays.fill(KEY, (byte) 0); }
        }
    }
}
