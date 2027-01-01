package com.repoguard.agent.worker;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.function.Supplier;
import com.repoguard.agent.review.execution.ReviewAttemptStageDurations;
import org.springframework.stereotype.Component;

@Component
record ReviewExecutionStageTimer(
    ReviewExecutionClock clock, ReviewExecutionMetricsRecorder metricsRecorder
) {
    ReviewExecutionStageTimer {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(metricsRecorder, "metricsRecorder");
    }

    <T> T record(String stage, Supplier<T> action) {
        return record(stage, null, action);
    }

    <T> T record(String stage, ReviewAttemptStageDurations stages, Supplier<T> action) {
        LocalDateTime startedAt = clock.now();
        String result = "failed";
        try {
            T value = action.get();
            result = "success";
            return value;
        } finally {
            Duration duration = Duration.between(startedAt, clock.now());
            metricsRecorder.recordStage(duration, stage, result);
            if (stages != null) stages.finish(stage, duration, "success".equals(result));
        }
    }

    void record(String stage, Runnable action) {
        record(stage, () -> {
            action.run();
            return null;
        });
    }
}
