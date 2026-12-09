package com.repoguard.agent.dto;

import java.util.List;

/** Redacted, attempt-scoped evidence. Null means the value was not recorded. */
public record AttemptSummary(long taskId, long attemptId, String inputCommit, String workerRevision,
    String status, Long durationMs, Integer inputTokens, Integer outputTokens, Long findingCount,
    List<ModelCalls> modelCalls) {
    public record ModelCalls(String provider, String model, String operation, String accountingStatus, long calls) { }
}
