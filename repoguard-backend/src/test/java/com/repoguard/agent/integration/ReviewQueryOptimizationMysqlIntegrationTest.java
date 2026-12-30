package com.repoguard.agent.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.repoguard.agent.config.MybatisPlusConfig;
import com.repoguard.agent.dto.ReviewQuery;
import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.mapper.ChangedFileMapper;
import com.repoguard.agent.mapper.ReviewFindingMapper;
import com.repoguard.agent.mapper.ReviewTaskMapper;
import com.repoguard.agent.mapper.ReviewTimelineMapper;
import com.repoguard.agent.review.ReviewTaskCursorCodec;
import com.repoguard.agent.review.task.ReviewFailureSummaryResolver;
import com.repoguard.agent.review.task.ReviewTaskListItemAssembler;
import com.repoguard.agent.security.AuthProperties;
import com.repoguard.agent.service.impl.ReviewTaskListQueryBuilder;
import com.repoguard.agent.service.impl.ReviewTaskQueryItemLoader;
import com.repoguard.agent.service.impl.ReviewTimelineQueryService;
import com.repoguard.agent.tenancy.TenantContext;
import com.repoguard.agent.tenancy.TenantProperties;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** Runs production mapper statements with the real tenant interceptor and MySQL parser. */
@EnabledIfEnvironmentVariable(named = "REPOGUARD_RUN_INTEGRATION_TESTS", matches = "true")
class ReviewQueryOptimizationMysqlIntegrationTest {
    private static JdbcTemplate jdbc;
    private static SqlSessionTemplate session;
    private long tenant;
    private long otherTenant;
    private long task;
    private long foreignTask;
    private long attempt;
    private long foreignAttempt;

    @BeforeAll
    static void open() throws Exception {
        var data = new DriverManagerDataSource(System.getenv("SPRING_DATASOURCE_URL"),
            System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "root"),
            System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD", ""));
        jdbc = new JdbcTemplate(data);
        Flyway.configure().dataSource(data).cleanDisabled(true)
            .initSql("SET SESSION sql_mode = REPLACE(@@SESSION.sql_mode, 'ONLY_FULL_GROUP_BY', '')")
            .locations("classpath:db/migration").load().migrate();
        var configuration = new MybatisConfiguration(); configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(ChangedFileMapper.class, ReviewFindingMapper.class,
            ReviewTaskMapper.class, ReviewTimelineMapper.class, com.repoguard.agent.mapper.DashboardMapper.class,
            com.repoguard.agent.mapper.ReviewExecutionAttemptMapper.class)) configuration.addMapper(mapper);
        var tenancy = new TenantProperties(); tenancy.setEnabled(true);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(data);
        factory.setConfiguration(configuration);
        factory.setPlugins(new MybatisPlusConfig().mybatisPlusInterceptor(tenancy));
        session = new SqlSessionTemplate(factory.getObject());
    }

    @BeforeEach
    void seed() {
        tenant = insert("insert into tenant(tenant_key,display_name) values(?,?)", UUID.randomUUID().toString(), "query fixture");
        otherTenant = insert("insert into tenant(tenant_key,display_name) values(?,?)", UUID.randomUUID().toString(), "foreign fixture");
        task = task(tenant); foreignTask = task(otherTenant);
        attempt = attempt(tenant, task); foreignAttempt = attempt(otherTenant, foreignTask);
    }

    @AfterEach
    void cleanup() {
        for (long id : new long[] {tenant, otherTenant}) {
            if (id == 0) continue;
            for (String table : new String[] {"review_finding", "changed_file", "review_timeline", "sarif_import_batch",
                "llm_usage_call", "llm_usage_month", "review_execution_attempt", "review_task", "tenant"}) {
                jdbc.update("delete from " + table + " where " + (table.equals("tenant") ? "id" : "tenant_id") + "=?", id);
            }
        }
    }

    @Test
    void dashboardCountsOnlyThisTenantsCallsAndKeepsUnsettledCostsSeparate() {
        jdbc.update("""
            update review_task set created_at='2026-10-02 10:00:00',finished_at='2026-10-02 10:00:30',
              llm_status='COMPLETED',llm_prompt_summary='reuseV1=1,1,0,0,120,0.002000; reusedChunks=1'
            where id in (?,?)
            """, task, foreignTask);
        for (long owner : new long[]{tenant, otherTenant}) {
            jdbc.update("insert into llm_usage_month(tenant_id,usage_month) values(?,'2026-10-01')", owner);
            for (String status : List.of("SETTLED", "UNKNOWN")) {
                jdbc.update("""
                    insert into llm_usage_call(tenant_id,call_key,usage_month,task_id,operation,provider,model_name,
                        request_fingerprint,status,accounted_tokens,accounted_cost,started_at)
                    values(?,?,'2026-10-01',?,'review','offline','fixture',?,?,100,?,utc_timestamp())
                    """, owner, status, task, "a".repeat(64), status,
                    owner == tenant && status.equals("SETTLED") ? 1 : 99);
            }
        }
        try (var _ = TenantContext.withTenant(tenant)) {
            var start = java.time.LocalDate.of(2026, 10, 1);
            var mapper = session.getMapper(com.repoguard.agent.mapper.DashboardMapper.class);
            assertThat(mapper.selectReviewUsage(start, start.plusMonths(1), start)).singleElement().satisfies(row -> {
                assertThat(row.calls()).isEqualTo(2L);
                assertThat(row.uncertain()).isOne();
                assertThat(row.cost()).isEqualByComparingTo("1");
                assertThat(row.reuse()).isEqualTo("reuseV1=1,1,0,0,120,0.002000");
            });
            assertThat(mapper.selectReviewUsage(start, start.plusDays(1), start)).isEmpty();
            jdbc.update("update review_task set llm_status='FAILED' where id=?", task);
            assertThat(mapper.selectReviewUsage(start, start.plusMonths(1), start)).hasSize(1);
            var statement = session.getConfiguration().getMappedStatement(
                com.repoguard.agent.mapper.DashboardMapper.class.getName() + ".selectReviewUsage");
            var sql = statement.getBoundSql(java.util.Map.of("start", start, "end", start.plusMonths(1),
                "month", start)).getSql();
            String plan = jdbc.queryForObject("explain analyze " + sql, String.class,
                start, start.plusMonths(1), start, start);
            assertThat(plan).containsIgnoringCase("limit: 2001").contains("actual time");
            jdbc.update("delete from llm_usage_call where tenant_id=?", tenant);
            assertThat(mapper.selectReviewUsage(start, start.plusMonths(1), start)).isEmpty();
            jdbc.update("update review_task set llm_status='COMPLETED' where id=?", task);
            assertThat(mapper.selectReviewUsage(start, start.plusMonths(1), start)).singleElement().satisfies(row -> {
                assertThat(row.calls()).isNull();
                assertThat(row.uncertain()).isNull();
                assertThat(row.cost()).isNull();
            });
        }
    }

    @Test
    void missingContextCannotInsertAnExplicitTenantId() {
        var mapper = session.getMapper(ReviewTaskMapper.class);
        ReviewTask candidate;
        try (var _ = TenantContext.withTenant(tenant)) { candidate = mapper.selectById(task); }
        candidate.setId(null);
        long before = jdbc.queryForObject("select count(*) from review_task", Long.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mapper.insertManualReview(candidate))
            .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select count(*) from review_task", Long.class)).isEqualTo(before);
    }

    @Test
    void concurrentHumanDecisionsCommitOnceAndLeaveTheLosingSnapshotUnchanged() throws Exception {
        jdbc.update("update review_task set status='PENDING_HUMAN_REVIEW',human_review_required=1,human_review_status='PENDING' where id=?", task);
        var store = new com.repoguard.agent.review.task.ReviewTaskTransitionStore(
            session.getMapper(ReviewTaskMapper.class), new com.repoguard.agent.review.ReviewTaskStateMachine());
        var ready = new java.util.concurrent.CountDownLatch(2);
        var begin = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> decide = () -> {
            try (var _ = TenantContext.withTenant(tenant)) {
                ReviewTask snapshot = store.findById(task);
                ready.countDown();
                if (!begin.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("decision start deadline");
                try {
                    store.completeHumanReview(snapshot, "APPROVED", "APPROVED", "fixture decision", "fixture reviewer", java.time.LocalDateTime.now());
                    assertThat(snapshot.getStatus()).isEqualTo("APPROVED");
                    return true;
                } catch (com.repoguard.agent.common.BusinessException conflict) {
                    assertThat(conflict.getErrorCode()).isEqualTo(com.repoguard.agent.common.ErrorCode.CONFLICT);
                    assertThat(snapshot.getStatus()).isEqualTo("PENDING_HUMAN_REVIEW");
                    return false;
                }
            }
        };
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = workers.submit(decide);
            var second = workers.submit(decide);
            try {
                assertThat(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                begin.countDown();
                assertThat(java.util.List.of(first.get(5, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(5, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            } finally { begin.countDown(); }
        }
        assertThat(jdbc.queryForObject("select status from review_task where id=?", String.class, task)).isEqualTo("APPROVED");
    }

    @Test
    void fullFindingCountsExcludeOldAttemptAndNonFindingsAndKeepEmptyFiles() {
        long file = file(tenant, task, attempt, "src/A.java");
        long empty = file(tenant, task, attempt, "src/Empty.java");
        long foreign = file(otherTenant, foreignTask, foreignAttempt, "src/A.java");
        for (int index = 0; index < 30; index++) finding(tenant, task, attempt, "FINDING", 1);
        finding(tenant, task, attempt, "FINDING", 0); finding(tenant, task, attempt, "SUMMARY", 1);
        finding(otherTenant, foreignTask, foreignAttempt, "FINDING", 1);
        var mapper = session.getMapper(ChangedFileMapper.class);
        try (TenantContext.Scope _ = TenantContext.withTenant(tenant)) {
            assertThat(mapper.selectFindingCountsForFiles(task, List.of(file, empty, foreign)))
                .containsExactlyInAnyOrder(new ChangedFileMapper.FileFindingCount(file, 30L),
                    new ChangedFileMapper.FileFindingCount(empty, 0L));
            assertThat(mapper.selectFindingCountsForFiles(foreignTask, List.of(foreign))).isEmpty();
        }
    }

    @Test
    void findingCountsAndFileFiltersKeepCaseAndAccentsDistinct() {
        long uppercase = file(tenant, task, attempt, "src/A.java");
        long lowercase = file(tenant, task, attempt, "src/a.java");
        long accented = file(tenant, task, attempt, "src/résumé.java");
        long plain = file(tenant, task, attempt, "src/resume.java");
        finding(tenant, task, attempt, "FINDING", 1);
        insert("insert into review_finding(tenant_id,task_id,attempt_id,category,file_path,current_attempt) values(?,?,?,'FINDING',?,1)",
            tenant, task, attempt, "src/résumé.java");
        var mapper = session.getMapper(ChangedFileMapper.class);
        try (TenantContext.Scope _ = TenantContext.withTenant(tenant)) {
            assertThat(mapper.selectFindingCountsForFiles(task, List.of(uppercase, lowercase, accented, plain)))
                .containsExactlyInAnyOrder(new ChangedFileMapper.FileFindingCount(uppercase, 1L),
                    new ChangedFileMapper.FileFindingCount(lowercase, 0L), new ChangedFileMapper.FileFindingCount(accented, 1L),
                    new ChangedFileMapper.FileFindingCount(plain, 0L));
            assertThat(mapper.selectChangedFilesWithFindings(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20), task).getRecords())
                .extracting(com.repoguard.agent.entity.ChangedFile::getId).containsExactly(uppercase, accented);
            assertThat(mapper.selectChangedFilesWithoutFindings(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20), task).getRecords())
                .extracting(com.repoguard.agent.entity.ChangedFile::getId).containsExactly(lowercase, plain);
        }
    }

    @Test
    void batchExportMetadataIsTaskAndTenantScopedAndOnlyProjectsToolIdentity() {
        long first = batch(tenant, task, attempt, "1");
        long second = batch(tenant, task, attempt, "2");
        long foreign = batch(otherTenant, foreignTask, foreignAttempt, "foreign");
        var mapper = session.getMapper(ReviewFindingMapper.class);
        try (TenantContext.Scope _ = TenantContext.withTenant(tenant)) {
            var rows = mapper.selectSarifExportBatches(task, List.of(first, second, foreign));
            assertThat(rows).extracting(ReviewFindingMapper.SarifImportBatchRow::getToolVersion)
                .containsExactlyInAnyOrder("1", "2");
            assertThat(rows).allSatisfy(row -> {
                assertThat(row.getTaskId()).isNull(); assertThat(row.getContentFingerprint()).isNull();
            });
            assertThat(mapper.selectSarifExportBatches(foreignTask, List.of(foreign))).isEmpty();
        }
    }

    @Test
    void statusProjectionStaysBoundedWithThirtyThousandEventsAndPreservesTenantIsolation() throws Exception {
        var rows = java.util.stream.IntStream.range(0, 30000)
            .mapToObj(index -> new Object[] {tenant, task, "event " + index, index}).toList();
        jdbc.batchUpdate("insert into review_timeline(tenant_id,task_id,label,event_time,status,sort_order) "
            + "values(?,?,?,utc_timestamp(),'DONE',?)", rows);
        timeline(tenant, task, "Review failed: category=llm_timeout", 15000);
        timeline(otherTenant, foreignTask, "foreign", 40000);
        var tasks = session.getMapper(ReviewTaskMapper.class);
        var timelines = new ReviewTimelineQueryService(session.getMapper(ReviewTimelineMapper.class));
        var loader = new ReviewTaskQueryItemLoader(tasks, new ReviewFailureSummaryResolver(new com.repoguard.agent.config.JacksonConfig().objectMapper()), timelines, new ReviewTaskListItemAssembler());
        try (TenantContext.Scope _ = TenantContext.withTenant(tenant)) {
            var full = timelines.loadByTaskId(task);
            var narrow = loader.loadStatusTask(task);
            assertThat(full).hasSize(30001);
            assertThat(timelines.loadLatestByTaskId(task, 1)).hasSize(1);
            assertThat(loader.loadLatestTimelineItem(task).label()).isEqualTo("event 29999");
            assertThat(loader.assembleStatus(narrow).failureCategory()).isEqualTo("llm_timeout");
            assertThat(narrow.getLlmPromptSummary()).isNull();
            assertThat(loader.loadStatusTask(foreignTask)).isNull();
            assertThat(loader.loadLatestTimelineItem(foreignTask)).isNull();
            long[] fullNanos = new long[10]; long[] boundedNanos = new long[10];
            for (int index = 0; index < 10; index++) {
                long start = System.nanoTime();
                timelines.loadByTaskId(task);
                fullNanos[index] = System.nanoTime() - start;
                start = System.nanoTime();
                loader.loadLatestTimelineItem(task); loader.assembleStatus(narrow);
                boundedNanos[index] = System.nanoTime() - start;
            }
            java.util.Arrays.sort(fullNanos); java.util.Arrays.sort(boundedNanos);
            System.out.printf("[status-fixture] rowsBefore=30001 rowsAfterAtMost=2 localReadP95BeforeMs=%.3f localReadP95AfterMs=%.3f%n",
                fullNanos[9] / 1e6, boundedNanos[9] / 1e6);
            assertThat(session.getMapper(ReviewTimelineMapper.class).selectLatestFailures(List.of(task)))
                .extracting(com.repoguard.agent.entity.ReviewTimeline::getLabel)
                .containsExactly("Review failed: category=llm_timeout");
            String failurePlan = jdbc.queryForObject("""
                EXPLAIN ANALYZE select task_id,label from (
                    select task_id,label,row_number() over(partition by task_id order by sort_order desc,id desc) failure_rank
                    from review_timeline where tenant_id=? and task_id=? and legacy_failure_event=1
                ) failures where failure_rank=1
                """, String.class, tenant, task);
            assertThat(failurePlan).contains("idx_review_timeline_legacy_failure")
                .containsPattern("(?s)Index lookup on review_timeline.*?rows=1 loops=1");
            System.out.println("[legacy-failure-index-plan] " + failurePlan);
            System.out.println("[status-fixture-plan] " + jdbc.queryForList(
                "EXPLAIN ANALYZE select * from review_timeline where tenant_id=? and task_id=? order by sort_order desc,id desc limit 1",
                tenant, task));
        }
        // Personal mode has no tenant predicate; its lookup must use the same index prefix.
        var personalConfiguration = new MybatisConfiguration();
        personalConfiguration.setMapUnderscoreToCamelCase(true);
        personalConfiguration.addMapper(ReviewTimelineMapper.class);
        var personalFactory = new MybatisSqlSessionFactoryBean();
        personalFactory.setDataSource(jdbc.getDataSource());
        personalFactory.setConfiguration(personalConfiguration);
        personalFactory.setPlugins(new MybatisPlusConfig().mybatisPlusInterceptor(new TenantProperties()));
        var personal = new SqlSessionTemplate(personalFactory.getObject()).getMapper(ReviewTimelineMapper.class);
        assertThat(personal.selectLatestFailures(List.of(task)))
            .extracting(com.repoguard.agent.entity.ReviewTimeline::getLabel)
            .containsExactly("Review failed: category=llm_timeout");
        String personalPlan = jdbc.queryForObject("""
            EXPLAIN ANALYZE select task_id,label from (
                select task_id,label,row_number() over(partition by task_id order by sort_order desc,id desc) failure_rank
                from review_timeline where task_id=? and legacy_failure_event=1
            ) failures where failure_rank=1
            """, String.class, task);
        assertThat(personalPlan).contains("idx_review_timeline_legacy_failure")
            .containsPattern("(?s)Index lookup on review_timeline.*?rows=1 loops=1");
        System.out.println("[personal-legacy-failure-index-plan] " + personalPlan);
    }

    @Test
    void legacyFailureIndexPreservesBinaryLabelsTiesAndOldWriterUpdates() {
        List<String> labels = List.of("Review failed", "Review failed: original", "review failed: wrong-case",
            "Review Failed: wrong-case", "Review failed ", "Review failedness", "Review failed:\nreason");
        for (int index = 0; index < labels.size(); index++) timeline(tenant, task, labels.get(index), index);
        assertThat(jdbc.queryForList("select legacy_failure_event from review_timeline where tenant_id=? and task_id=? order by sort_order,id",
            Integer.class, tenant, task)).containsExactly(1, 1, 0, 0, 0, 0, 1);
        timeline(tenant, task, "Review failed: tied-first", 20);
        timeline(tenant, task, "Review failed: tied-last", 20);
        timeline(otherTenant, foreignTask, "Review failed: foreign", 100);
        var mapper = session.getMapper(ReviewTimelineMapper.class);
        try (var _ = TenantContext.withTenant(tenant)) {
            assertThat(mapper.selectLatestFailures(List.of(task, foreignTask)))
                .extracting(com.repoguard.agent.entity.ReviewTimeline::getLabel).containsExactly("Review failed: tied-last");
            jdbc.update("update review_timeline set label='ordinary' where tenant_id=? and task_id=? and label='Review failed: tied-last'", tenant, task);
            assertThat(mapper.selectLatestFailures(List.of(task)))
                .extracting(com.repoguard.agent.entity.ReviewTimeline::getLabel).containsExactly("Review failed: tied-first");
            jdbc.update("delete from review_timeline where tenant_id=? and task_id=? and label='Review failed: tied-first'", tenant, task);
            assertThat(mapper.selectLatestFailures(List.of(task)))
                .extracting(com.repoguard.agent.entity.ReviewTimeline::getLabel).containsExactly("Review failed:\nreason");
            jdbc.update("update review_timeline set label='Review failed: updated' where tenant_id=? and task_id=? and label='ordinary'", tenant, task);
            assertThat(mapper.selectLatestFailures(List.of(task)))
                .extracting(com.repoguard.agent.entity.ReviewTimeline::getLabel).containsExactly("Review failed: updated");
            assertThat(mapper.selectLatestFailures(List.of(foreignTask))).isEmpty();
        }
    }

    @Test
    void structuredFailureIsAtomicAndOldAttemptOrDuplicateCannotOverwriteIt() {
        jdbc.update("update review_task set status='REVIEWING',current_attempt_id=?,review_claimed_by='fixture-claim' where id=?", attempt, task);
        var tasks = session.getMapper(ReviewTaskMapper.class);
        var claims = new com.repoguard.agent.worker.ReviewTaskClaimService(tasks,
            new com.repoguard.agent.review.ReviewTaskStateMachine(),
            session.getMapper(com.repoguard.agent.mapper.ReviewExecutionAttemptMapper.class));
        try (TenantContext.Scope _ = TenantContext.withTenant(tenant)) {
            var current = tasks.selectById(task);
            current.setStatus("FAILED");
            current.setFailureDetailsJson(new com.repoguard.agent.review.task.ReviewFailureSummaryResolver.ReviewFailureDetails(
                "llm_timeout", true, "LLM", attempt, "").toJson(new com.repoguard.agent.config.JacksonConfig().objectMapper()));
            var stale = tasks.selectById(task);
            stale.setCurrentAttemptId(attempt + 999);
            stale.setStatus("FAILED");
            stale.setFailureDetailsJson(current.getFailureDetailsJson());
            assertThat(claims.writeTerminalStateIfClaimOwned(stale, "fixture-claim")).isFalse();
            assertThat(tasks.selectById(task).getFailureDetailsJson()).isNull();
            assertThat(claims.writeTerminalStateIfClaimOwned(current, "fixture-claim")).isTrue();
            var stored = tasks.selectById(task);
            assertThat(stored.getStatus()).isEqualTo("FAILED");
            assertThat(com.repoguard.agent.review.task.ReviewFailureSummaryResolver.ReviewFailureDetails.parse(stored.getFailureDetailsJson(), new com.repoguard.agent.config.JacksonConfig().objectMapper()).orElseThrow().attemptId())
                .isEqualTo(attempt);
            assertThat(claims.writeTerminalStateIfClaimOwned(current, "fixture-claim")).isFalse();
            var loader = new ReviewTaskQueryItemLoader(tasks, new ReviewFailureSummaryResolver(new com.repoguard.agent.config.JacksonConfig().objectMapper()),
                new ReviewTimelineQueryService(session.getMapper(ReviewTimelineMapper.class)), new ReviewTaskListItemAssembler());
            assertThat(loader.assembleStatus(loader.loadStatusTask(task)).failureCategory()).isEqualTo("llm_timeout");
        }
    }

    @Test
    void narrowListAndLatestFailureSummaryPreserveThePublicListItem() {
        jdbc.update("update review_task set llm_prompt_summary=?,llm_cost_snapshot_json=JSON_OBJECT('large',?) where id=?",
            "p".repeat(1000), "c".repeat(30000), task);
        for (int index = 0; index < 500; index++) timeline(tenant, task, "normal event " + index, index);
        timeline(tenant, task, "Review failed: previous", 10);
        timeline(tenant, task, "Review failed: llm_timeout", 20);
        timeline(tenant, task, "review failed: wrong-case", 999);
        timeline(otherTenant, foreignTask, "Review failed: foreign", 999);
        var auth = new AuthProperties(); auth.setTokenSecret("query-fixture-key-for-cursor-codec-32-characters");
        var builder = new ReviewTaskListQueryBuilder(new ReviewTaskCursorCodec(auth));
        var tasks = session.getMapper(ReviewTaskMapper.class);
        var timelines = new ReviewTimelineQueryService(session.getMapper(ReviewTimelineMapper.class));
        var loader = new ReviewTaskQueryItemLoader(tasks, new ReviewFailureSummaryResolver(new com.repoguard.agent.config.JacksonConfig().objectMapper()), timelines, new ReviewTaskListItemAssembler());
        try (TenantContext.Scope _ = TenantContext.withTenant(tenant)) {
            ReviewTask full = tasks.selectById(task);
            ReviewTask narrow = tasks.selectList(builder.build(new ReviewQuery(1, 20, null, null, null, null, null, null))).getFirst();
            assertThat(narrow.getId()).isEqualTo(task);
            assertThat(narrow.getLlmPromptSummary()).isNull(); assertThat(narrow.getLlmCostSnapshotJson()).isNull();
            assertThat(full.getLlmPromptSummary()).hasSize(1000);
            var all = timelines.loadByTaskId(task);
            var latest = loader.loadTimelinesByTaskId(List.of(narrow)).get(task);
            assertThat(all).hasSize(503); assertThat(latest).hasSize(1);
            assertThat(latest.getFirst().getLabel()).isEqualTo("Review failed: llm_timeout");
            assertThat(loader.assemble(narrow, latest)).isEqualTo(loader.assemble(full, all));
            assertThat(tasks.selectById(foreignTask)).isNull();
            assertThat(session.getMapper(ReviewTimelineMapper.class).selectLatestFailures(List.of(foreignTask))).isEmpty();
            System.out.printf("[query-fixture] timelineRowsBefore=%d after=%d omittedPayloadValueBytes=%d%n",
                all.size(), latest.size(), 31000);
        }
    }

    private static long task(long tenant) {
        return insert("""
            insert into review_task(tenant_id,pr_number,title,repository,organization,commit_sha,branch_name,
                status,risk_level,llm_status,created_at) values(?,1,'fixture','repo','org',?,'main','FAILED','LOW','FAILED',utc_timestamp())
            """, tenant, "a".repeat(40));
    }

    private static long attempt(long tenant, long task) {
        return insert("""
            insert into review_execution_attempt(tenant_id,task_id,attempt_no,generation,commit_sha,input_fingerprint,
                status,queued_at,started_at,created_at) values(?,?,1,1,?,?,'COMPLETED',utc_timestamp(),utc_timestamp(),utc_timestamp())
            """, tenant, task, "a".repeat(40), "b".repeat(64));
    }

    private static long file(long tenant, long task, long attempt, String path) {
        return insert("insert into changed_file(tenant_id,task_id,attempt_id,file_path,change_type) values(?,?,?,?,'MODIFIED')",
            tenant, task, attempt, path);
    }

    private static void finding(long tenant, long task, long attempt, String category, int current) {
        insert("insert into review_finding(tenant_id,task_id,attempt_id,category,file_path,current_attempt) values(?,?,?,?,'src/A.java',?)",
            tenant, task, attempt, category, current);
    }

    private static long batch(long tenant, long task, long attempt, String version) {
        return insert("""
            insert into sarif_import_batch(tenant_id,task_id,attempt_id,tool_name,tool_version,commit_sha,content_fingerprint)
                values(?,?,?,'fixture',?,?,?)
            """, tenant, task, attempt, version, "a".repeat(40), UUID.randomUUID().toString().replace("-", "").repeat(2));
    }

    private static void timeline(long tenant, long task, String label, int order) {
        insert("insert into review_timeline(tenant_id,task_id,label,event_time,status,sort_order) values(?,?,?,utc_timestamp(),'DONE',?)",
            tenant, task, label, order);
    }

    private static long insert(String sql, Object... values) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            return statement;
        }, keys);
        return java.util.Objects.requireNonNull(keys.getKey()).longValue();
    }
}
