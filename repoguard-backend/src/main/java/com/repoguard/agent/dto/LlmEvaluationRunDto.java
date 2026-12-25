package com.repoguard.agent.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** Public evaluation run progress; source and patch content are never exposed. */
public record LlmEvaluationRunDto(
    String runId,
    String runKey,
    String status,
    int totalSamples,
    int completedSamples,
    long totalTokens,
    BigDecimal totalCost,
    Long reportId,
    String failureCode,
    LocalDateTime submittedAt,
    LocalDateTime startedAt,
    LocalDateTime finishedAt,
    Diagnostics diagnostics,
    LocalDateTime payloadPurgedAt
) {
    public LlmEvaluationRunDto(String runId, String runKey, String status, int totalSamples,
        int completedSamples, long totalTokens, BigDecimal totalCost, Long reportId, String failureCode,
        LocalDateTime submittedAt, LocalDateTime startedAt, LocalDateTime finishedAt, Diagnostics diagnostics) {
        this(runId, runKey, status, totalSamples, completedSamples, totalTokens, totalCost, reportId,
            failureCode, submittedAt, startedAt, finishedAt, diagnostics, null);
    }
    public LlmEvaluationRunDto(String runId, String runKey, String status, int totalSamples,
        int completedSamples, long totalTokens, BigDecimal totalCost, Long reportId, String failureCode,
        LocalDateTime submittedAt, LocalDateTime startedAt, LocalDateTime finishedAt) {
        this(runId, runKey, status, totalSamples, completedSamples, totalTokens, totalCost, reportId,
            failureCode, submittedAt, startedAt, finishedAt, null);
    }

    /** A diagnostic never produces a promotable evaluation report. */
    public record BudgetStop(String phase, long requiredTokens, long maxTokens,
        BigDecimal requiredCost, BigDecimal maxCost) { }

    public record Diagnostics(java.util.List<String> sampleIds, java.util.List<SampleDiagnostic> samples,
        BudgetStop budgetStop, String promptVersion, Boolean extendedChunkOutput) {
        public Diagnostics(java.util.List<String> ids, java.util.List<SampleDiagnostic> samples, BudgetStop stop, String prompt) {
            this(ids, samples, stop, prompt, false);
        }
        public Diagnostics(java.util.List<String> sampleIds, java.util.List<SampleDiagnostic> samples) {
            this(sampleIds, samples, null, null);
        }
        public Diagnostics {
            extendedChunkOutput = Boolean.TRUE.equals(extendedChunkOutput);
            sampleIds = java.util.List.copyOf(sampleIds);
            samples = java.util.List.copyOf(samples);
        }
    }

    public record Truncation(String stage, String reason, int outputLimit, Integer thinkingBudget,
        Integer completionTokens, Integer promptTokens, Integer chunkIndex, Integer chunkTotal, Integer changedLines,
        java.util.List<Integer> fileOrdinals) {
        public Truncation {
            fileOrdinals = fileOrdinals == null ? java.util.List.of() : java.util.List.copyOf(fileOrdinals);
        }
    }

    public record FindingSignal(String source, String dimension, String severity, String confidence,
        String verification, Integer fileOrdinal, Integer lineNumber, String anchorReason, Integer reportedLine,
        String issueCategory, String triggerCategory, Integer evidenceLine, Integer decisionLine, String matchReason) { }

    public record RemovedCandidate(Integer fileOrdinal, Integer lineNumber, String issueCategory, boolean rejected,
        boolean evidenceSupported, boolean preconditionsSatisfied, boolean addedLineValid, boolean protectionPresent) { }

    public record InputCounts(int raw, int emptyArrays, int missing, int nullFields, int invalid,
        int singleObjects, int discarded, int failures) { }

    public record CandidateCounts(int parsed, int scored, int afterVerification) { }

    public record SampleDiagnostic(String sampleId, String status, String failureCode,
        long totalTokens, BigDecimal estimatedCost, String usageSource, String costSource,
        LlmUsageCostSnapshot costSnapshot, Boolean expectedFinding, Boolean predictedFinding,
        Long ruleFindingCount, Long llmFindingCount, java.util.List<Truncation> truncations,
        java.util.List<FindingSignal> findingSignals, Integer excludedModelCount, Boolean retainedFinding,
        Boolean modelLocationHit, Boolean ruleLocationHit, Boolean blindDiagnostic, CandidateCounts candidateCounts,
        InputCounts inputCounts, java.util.List<RemovedCandidate> removedCandidates) {
        public SampleDiagnostic {
            removedCandidates = removedCandidates == null ? null : java.util.List.copyOf(removedCandidates);
            findingSignals = findingSignals == null ? null : java.util.List.copyOf(findingSignals);
            truncations = truncations == null ? java.util.List.of() : java.util.List.copyOf(truncations);
        }
        public SampleDiagnostic(String sampleId, String status, String failureCode,
            long totalTokens, BigDecimal estimatedCost, String usageSource, String costSource,
            LlmUsageCostSnapshot costSnapshot) {
            this(sampleId, status, failureCode, totalTokens, estimatedCost, usageSource, costSource,
                costSnapshot, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }

        public SampleDiagnostic(String sampleId, String status, String failureCode,
            long totalTokens, BigDecimal estimatedCost, String usageSource, String costSource) {
            this(sampleId, status, failureCode, totalTokens, estimatedCost, usageSource, costSource, null);
        }
    }
}
