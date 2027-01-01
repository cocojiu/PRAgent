package com.repoguard.agent.review.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.Test;

class ReviewPhaseTimingTest {
    @Test
    void emitsOnlyForTheSelectedTenantAndDoesNotLeakNames() {
        String name = "repoguard.stage.scope";
        String old = System.getProperty(name);
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("repoguard.stages");
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        var previous = log.getLevel();
        log.setLevel(ch.qos.logback.classic.Level.INFO);
        events.start();
        log.addAppender(events);
        try {
            assertThat(ReviewAttemptStageDurations.identity(45L, "tenantA", "secretRepo")).isNull();
            System.setProperty(name, "41/tenantA/secretRepo");
            try (var _ = com.repoguard.agent.tenancy.TenantContext.withTenant(42L)) {
                assertThat(ReviewAttemptStageDurations.identity(45L, "tenantA", "secretRepo")).isNull();
            }
            try (var _ = com.repoguard.agent.tenancy.TenantContext.withTenant(41L)) {
                assertThat(ReviewAttemptStageDurations.identity(45L, "tenantA", "another")).isNull();
                var task = new com.repoguard.agent.entity.ReviewTask();
                task.setId(45L);
                task.setOrganization("tenantA");
                task.setRepository("secretRepo");
                var attempt = new com.repoguard.agent.entity.ReviewExecutionAttempt();
                attempt.setAttemptNo(2);
                var timing = new ReviewAttemptStageDurations();
                timing.bind(task, attempt);
                try (var _ = org.slf4j.MDC.putCloseable("repository", "secretRepo")) {
                    timing.finish("review", java.time.Duration.ZERO, true);
                    timing.finish("diff_fetch", java.time.Duration.ofMillis(7), true);
                    assertThat(org.slf4j.MDC.get("repository")).isEqualTo("secretRepo");
                }
                timing.run(null, () -> {
                    assertThatThrownBy(() -> ReviewAttemptStageDurations.measure(ReviewAttemptStageDurations.Phase.RULES,
                        () -> { throw new IllegalStateException(); })).isInstanceOf(IllegalStateException.class);
                });
            }
            assertThat(events.list).hasSize(2);
            assertThat(new com.repoguard.agent.common.SanitizingMessageConverter().convert(events.list.getLast())).matches(
                "STAGE_V1 [a-f0-9]{64} [a-f0-9]{64} [a-f0-9-]{36} rules [0-9]+ [0-9]+ failed true");
        } finally {
            log.setLevel(previous);
            log.detachAppender(events);
            events.stop();
            if (old == null) System.clearProperty(name); else System.setProperty(name, old);
        }
    }

    @Test
    void keepsRetryQueueTimeWithinTheTaskLifetime() {
        var start = LocalDateTime.parse("2026-12-31T00:00:00");
        var created = start.minusHours(1);
        new ReviewAttemptStageDurations().run(start.minusSeconds(5), () ->
            assertThat(ReviewAttemptStageDurations.queueTime(created, start)).isEqualTo(start.minusSeconds(5)));
        for (var invalid : new LocalDateTime[]{null, start.plusSeconds(5), created.minusSeconds(1)}) {
            new ReviewAttemptStageDurations().run(invalid, () ->
                assertThat(ReviewAttemptStageDurations.queueTime(created, start)).isEqualTo(created));
        }
    }

    @Test
    void isolatesWorkerAttemptsAndCapturesFailedAndParallelCalls() {
        new ReviewAttemptStageDurations().run(null, () -> {
            assertThat(ReviewAttemptStageDurations.summary()).isNull();
            ReviewAttemptStageDurations.measure(ReviewAttemptStageDurations.Phase.RULES, () -> 1);
            assertThat(ReviewAttemptStageDurations.summary()).contains("模型请求 未执行");
            FutureTask<Integer> task = new FutureTask<>(ReviewAttemptStageDurations.capture(() -> ReviewAttemptStageDurations.measure(ReviewAttemptStageDurations.Phase.MODEL, () -> 7)));
            Thread.startVirtualThread(task);
            try {
                assertThat(task.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(7);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            assertThatThrownBy(() -> ReviewAttemptStageDurations.measure(ReviewAttemptStageDurations.Phase.MODEL, () -> { throw new IllegalStateException(); }))
                .isInstanceOf(IllegalStateException.class);
            new ReviewAttemptStageDurations().run(null, () -> assertThat(ReviewAttemptStageDurations.summary()).isNull());
            assertThat(ReviewAttemptStageDurations.summary()).contains("规则扫描 1 次", "模型请求 2 次");
        });
        assertThat(ReviewAttemptStageDurations.summary()).isNull();
    }
}
