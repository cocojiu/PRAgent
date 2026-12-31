package com.repoguard.agent.review.execution;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LongSummaryStatistics;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

public final class ReviewAttemptStageDurations {

    private static final ScopedValue<ReviewAttemptStageDurations> CURRENT = ScopedValue.newInstance();
    private final LongSummaryStatistics rules = new LongSummaryStatistics();
    private final LongSummaryStatistics model = new LongSummaryStatistics();
    private LocalDateTime queuedAt;
    private long diffFetchMs;
    private long reviewMs;
    private long persistMs;

    public void add(String stage, Duration duration) {
        long millis = Math.max(0L, duration == null ? 0L : duration.toMillis());
        switch (stage) {
            case "diff_fetch" -> diffFetchMs = saturatedAdd(diffFetchMs, millis);
            case "review" -> reviewMs = saturatedAdd(reviewMs, millis);
            case "db_write", "claim" -> persistMs = saturatedAdd(persistMs, millis);
            default -> {
                // Unknown stages are still emitted as metrics, but are not part
                // of the stable Attempt persistence contract.
            }
        }
    }

    public long diffFetchMs() { return diffFetchMs; }
    public long reviewMs() { return reviewMs; }
    public long persistMs() { return persistMs; }

    private long saturatedAdd(long current, long additional) {
        return Long.MAX_VALUE - current < additional ? Long.MAX_VALUE : current + additional;
    }

    public void run(LocalDateTime queued, Runnable work) {
        queuedAt = queued;
        ScopedValue.where(CURRENT, this).run(work);
    }

    public static <T> Callable<T> capture(Callable<T> work) {
        if (!CURRENT.isBound()) return work;
        var timing = CURRENT.get();
        return () -> ScopedValue.where(CURRENT, timing).call(work::call);
    }

    static LocalDateTime queueTime(LocalDateTime created, LocalDateTime started) {
        var time = CURRENT.isBound() ? CURRENT.get().queuedAt : null;
        if (time != null && !time.isAfter(started) && (created == null || !time.isBefore(created))) return time;
        return created == null ? started : created;
    }

    public enum Phase { RULES, MODEL }

    public static <T> T measure(Phase phase, Supplier<T> work) {
        if (!CURRENT.isBound()) return work.get();
        var scope = CURRENT.get();
        var counter = phase == Phase.RULES ? scope.rules : scope.model;
        long start = System.nanoTime();
        try {
            return work.get();
        } finally {
            long nanos = System.nanoTime() - start;
            synchronized (counter) { counter.accept(nanos); }
        }
    }

    public static String summary() {
        if (!CURRENT.isBound()) return null;
        var scope = CURRENT.get();
        String rules = label(scope.rules), model = label(scope.model);
        if (rules == null && model == null) return null;
        return "规则扫描 " + (rules == null ? "未执行" : rules)
            + " · 模型请求 " + (model == null ? "未执行" : model) + "（并行耗时可重叠）";
    }

    private static String label(LongSummaryStatistics counter) {
        synchronized (counter) {
            long nanos = counter.getSum();
            return counter.getCount() == 0 ? null : counter.getCount() + " 次，累计 "
                + (nanos < 1_000_000 ? "<1" : nanos / 1_000_000) + " ms";
        }
    }
}
