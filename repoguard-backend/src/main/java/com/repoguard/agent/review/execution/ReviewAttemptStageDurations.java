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
    private String identity;
    private boolean retry;

    public static String identity(Long task, String owner, String repo) {
        String enabled = System.getProperty("repoguard.stage.scope");
        if (enabled == null || task == null || owner == null || repo == null) return null;
        Long tenant = com.repoguard.agent.tenancy.TenantContext.currentTenantId();
        if (tenant == null || !enabled.equals(tenant + "/" + owner + "/" + repo)) return null;
        try {
            var sha = java.security.MessageDigest.getInstance("SHA-256");
            var hex = java.util.HexFormat.of();
            return hex.formatHex(sha.digest(enabled.getBytes(java.nio.charset.StandardCharsets.UTF_8))) + " "
                + hex.formatHex(sha.digest((enabled + "/" + task).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ignored) {
            return null;
        }
    }

    public static void emit(String key, String stage, long ms, boolean success, boolean retry) {
        if (key == null || ms < 0) return;
        var context = org.slf4j.MDC.getCopyOfContextMap();
        try {
            org.slf4j.MDC.clear();
            org.slf4j.LoggerFactory.getLogger("repoguard.stages").info("STAGE_V1 {} {} {} {} {} {} {}", key,
                java.util.UUID.randomUUID(), stage, System.currentTimeMillis(), ms, success ? "ok" : "failed", retry);
        } finally {
            if (context != null) org.slf4j.MDC.setContextMap(context);
        }
    }

    public void bind(com.repoguard.agent.entity.ReviewTask task, com.repoguard.agent.entity.ReviewExecutionAttempt attempt) {
        if (attempt == null) return;
        identity = identity(task.getId(), task.getOrganization(), task.getRepository());
        retry = attempt.getAttemptNo() != null && attempt.getAttemptNo() > 1;
        if (identity != null && attempt.getQueuedAt() != null && attempt.getStartedAt() != null)
            emit(identity, "queue", Duration.between(attempt.getQueuedAt(), attempt.getStartedAt()).toMillis(), true, retry);
    }

    public void finish(String stage, Duration duration, boolean success) {
        add(stage, duration);
        if ("diff_fetch".equals(stage) || "db_write".equals(stage))
            emit(identity, stage, duration.toMillis(), success, retry);
    }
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
        boolean success = false;
        try {
            T result = work.get();
            success = true;
            return result;
        } finally {
            long nanos = System.nanoTime() - start;
            synchronized (counter) { counter.accept(nanos); }
            emit(scope.identity, phase == Phase.RULES ? "rules" : "model", nanos / 1_000_000, success, scope.retry);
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
