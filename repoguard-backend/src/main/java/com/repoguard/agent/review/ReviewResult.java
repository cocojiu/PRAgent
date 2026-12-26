package com.repoguard.agent.review;
import com.repoguard.agent.dto.LlmUsageCostSnapshot;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

public record ReviewResult(
    String riskLevel,
    String llmStatus,
    String statusDetail,
    List<ReviewFindingResult> findings,
    String llmProvider,
    String llmModel,
    Integer llmDurationMs,
    String llmParseStatus,
    String llmPromptSummary,
    Integer llmPromptTokens,
    Integer llmCompletionTokens,
    Integer llmTotalTokens,
    BigDecimal llmEstimatedCost,
    ReviewExecutionProvenance executionProvenance,
    LlmUsageCostSnapshot costSnapshot,
    @com.fasterxml.jackson.annotation.JsonIgnore Set<Long> suppressionHits
) {

    public ReviewResult(String riskLevel, String llmStatus, String statusDetail, List<ReviewFindingResult> findings,
        String llmProvider, String llmModel, Integer llmDurationMs, String llmParseStatus, String llmPromptSummary,
        Integer llmPromptTokens, Integer llmCompletionTokens, Integer llmTotalTokens, BigDecimal llmEstimatedCost,
        ReviewExecutionProvenance executionProvenance, LlmUsageCostSnapshot costSnapshot) {
        this(riskLevel, llmStatus, statusDetail, findings, llmProvider, llmModel, llmDurationMs, llmParseStatus,
            llmPromptSummary, llmPromptTokens, llmCompletionTokens, llmTotalTokens, llmEstimatedCost,
            executionProvenance, costSnapshot, Set.of());
    }

    public ReviewResult(String riskLevel, String llmStatus, String statusDetail, List<ReviewFindingResult> findings,
        String llmProvider, String llmModel, Integer llmDurationMs, String llmParseStatus, String llmPromptSummary,
        Integer llmPromptTokens, Integer llmCompletionTokens, Integer llmTotalTokens, BigDecimal llmEstimatedCost,
        ReviewExecutionProvenance executionProvenance) {
        this(riskLevel, llmStatus, statusDetail, findings, llmProvider, llmModel, llmDurationMs, llmParseStatus,
            llmPromptSummary, llmPromptTokens, llmCompletionTokens, llmTotalTokens, llmEstimatedCost,
            executionProvenance, null);
    }

    public ReviewResult withCostSnapshot(LlmUsageCostSnapshot snapshot) {
        return new ReviewResult(riskLevel, llmStatus, statusDetail, findings, llmProvider, llmModel, llmDurationMs,
            llmParseStatus, llmPromptSummary, llmPromptTokens, llmCompletionTokens, llmTotalTokens, llmEstimatedCost,
            executionProvenance, snapshot, suppressionHits);
    }

    public ReviewResult {
        suppressionHits = suppressionHits == null ? Set.of() : Set.copyOf(suppressionHits);
        executionProvenance = executionProvenance == null
            ? ReviewExecutionProvenance.rulesOnly()
            : executionProvenance;
    }

    public ReviewResult(String riskLevel, String llmStatus, String statusDetail,
        List<ReviewFindingResult> findings, String llmProvider, String llmModel, Integer llmDurationMs,
        String llmParseStatus, String llmPromptSummary, Integer llmPromptTokens, Integer llmCompletionTokens,
        Integer llmTotalTokens, BigDecimal llmEstimatedCost) {
        this(riskLevel, llmStatus, statusDetail, findings, llmProvider, llmModel, llmDurationMs, llmParseStatus,
            llmPromptSummary, llmPromptTokens, llmCompletionTokens, llmTotalTokens, llmEstimatedCost,
            ReviewExecutionProvenance.rulesOnly());
    }
    public ReviewResult(String riskLevel, String llmStatus, String statusDetail, List<ReviewFindingResult> findings) {
        this(riskLevel, llmStatus, statusDetail, findings, null, null, null, null, null, null, null, null, null);
    }

    public static ReviewResult completed(String riskLevel, List<ReviewFindingResult> findings) {
        return new ReviewResult(riskLevel, LlmStatus.COMPLETED.code(), null, findings);
    }

    public static ReviewResult completed(String riskLevel, List<ReviewFindingResult> findings, String llmProvider,
        String llmModel, Integer llmDurationMs, String llmParseStatus, String llmPromptSummary) {
        return completed(riskLevel, findings, llmProvider, llmModel, llmDurationMs, llmParseStatus, llmPromptSummary, null, null, null, null);
    }

    public static ReviewResult completed(String riskLevel, List<ReviewFindingResult> findings, String llmProvider,
        String llmModel, Integer llmDurationMs, String llmParseStatus, String llmPromptSummary,
        Integer llmPromptTokens, Integer llmCompletionTokens, Integer llmTotalTokens, BigDecimal llmEstimatedCost) {
        return completed(riskLevel, findings, llmProvider, llmModel, llmDurationMs, llmParseStatus,
            llmPromptSummary, llmPromptTokens, llmCompletionTokens, llmTotalTokens, llmEstimatedCost,
            ReviewExecutionProvenance.rulesOnly());
    }

    public static ReviewResult completed(String riskLevel, List<ReviewFindingResult> findings, String llmProvider,
        String llmModel, Integer llmDurationMs, String llmParseStatus, String llmPromptSummary,
        Integer llmPromptTokens, Integer llmCompletionTokens, Integer llmTotalTokens, BigDecimal llmEstimatedCost,
        ReviewExecutionProvenance executionProvenance) {
        return new ReviewResult(riskLevel, LlmStatus.COMPLETED.code(), null, findings, llmProvider, llmModel,
            llmDurationMs, normalizeLlmParseStatus(llmParseStatus), llmPromptSummary, llmPromptTokens,
            llmCompletionTokens, llmTotalTokens, llmEstimatedCost, executionProvenance);
    }

    public static ReviewResult fallback(String riskLevel, String statusDetail, List<ReviewFindingResult> findings) {
        return new ReviewResult(riskLevel, LlmStatus.FALLBACK.code(), statusDetail, findings);
    }

    public static ReviewResult fallback(String riskLevel, String statusDetail, List<ReviewFindingResult> findings,
        String llmProvider, String llmModel, Integer llmDurationMs, String llmPromptSummary) {
        return fallback(riskLevel, statusDetail, findings, llmProvider, llmModel, llmDurationMs, llmPromptSummary,
            ReviewExecutionProvenance.rulesOnly());
    }

    public static ReviewResult fallback(String riskLevel, String statusDetail, List<ReviewFindingResult> findings,
        String llmProvider, String llmModel, Integer llmDurationMs, String llmPromptSummary,
        ReviewExecutionProvenance executionProvenance) {
        return new ReviewResult(riskLevel, LlmStatus.FALLBACK.code(), statusDetail, findings, llmProvider,
            llmModel, llmDurationMs, LlmParseStatus.FALLBACK.code(), llmPromptSummary, null, null, null, null,
            executionProvenance);
    }

    public ReviewResult withIncompleteInput(String reason, String promptMarker) {
        String adjustedParseStatus = LlmStatus.from(llmStatus) == LlmStatus.FALLBACK
            ? LlmParseStatus.FALLBACK.code()
            : LlmParseStatus.PARTIAL_FALLBACK.code();
        return withDetails(reason, adjustedParseStatus, appendLimited(llmPromptSummary, promptMarker, 1024));
    }

    public ReviewResult withStatusDetail(String detail) {
        return withDetails(detail, llmParseStatus, llmPromptSummary);
    }

    private ReviewResult withDetails(String detail, String parseStatus, String promptSummary) {
        return new ReviewResult(riskLevel, llmStatus, appendLimited(statusDetail, detail, 512), findings,
            llmProvider, llmModel, llmDurationMs, parseStatus, promptSummary, llmPromptTokens,
            llmCompletionTokens, llmTotalTokens, llmEstimatedCost, executionProvenance, costSnapshot, suppressionHits);
    }

    ReviewResult withPolicyFindings(String risk, List<ReviewFindingResult> adjusted, Set<Long> hits) {
        return new ReviewResult(risk, llmStatus, statusDetail, adjusted, llmProvider, llmModel, llmDurationMs,
            llmParseStatus, llmPromptSummary, llmPromptTokens, llmCompletionTokens, llmTotalTokens, llmEstimatedCost,
            executionProvenance, costSnapshot, hits);
    }

    private static String normalizeLlmParseStatus(String llmParseStatus) {
        if (llmParseStatus == null || llmParseStatus.isBlank()) {
            return null;
        }
        return LlmParseStatus.from(llmParseStatus).code();
    }

    private static String appendLimited(String current, String additional, int maxLength) {
        String left = current == null || current.isBlank() ? null : current.trim();
        String right = additional == null || additional.isBlank() ? null : additional.trim();
        String combined;
        if (left == null) {
            combined = right;
        } else if (right == null) {
            combined = left;
        } else {
            combined = left + "; " + right;
        }
        if (combined == null || combined.length() <= maxLength) {
            return combined;
        }
        return combined.substring(0, maxLength);
    }

}
