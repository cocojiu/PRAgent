package com.repoguard.agent.review.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.Test;

class ReviewPhaseTimingTest {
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
