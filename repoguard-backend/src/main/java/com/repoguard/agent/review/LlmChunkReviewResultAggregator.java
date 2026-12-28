package com.repoguard.agent.review;
import com.repoguard.agent.dto.LlmUsageCostSnapshot;

import com.repoguard.agent.review.ReviewPolicySettings;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Merges ordered LLM and fallback chunk outcomes into one review result. */
final class LlmChunkReviewResultAggregator {

    private final LlmReviewPromptBuilder promptBuilder;
    private final LlmRuleReviewMerger reviewMerger;
    private final LlmReviewCostEstimator costEstimator;

    LlmChunkReviewResultAggregator(
        LlmReviewPromptBuilder promptBuilder,
        LlmRuleReviewMerger reviewMerger,
        LlmReviewCostEstimator costEstimator
    ) {
        this.promptBuilder = Objects.requireNonNull(promptBuilder, "promptBuilder");
        this.reviewMerger = Objects.requireNonNull(reviewMerger, "reviewMerger");
        this.costEstimator = Objects.requireNonNull(costEstimator, "costEstimator");
    }

    ReviewResult aggregate(
        ReviewPolicySettings settings,
        PullRequestDiff fullDiff,
        List<PullRequestDiffChunk> chunks,
        List<LlmChunkReviewOutcome> outcomes
    ) {
        return aggregate(settings, fullDiff, chunks, outcomes, LlmReviewContext.legacy(), 0);
    }

    ReviewResult aggregate(
        ReviewPolicySettings settings,
        PullRequestDiff fullDiff,
        List<PullRequestDiffChunk> chunks,
        List<LlmChunkReviewOutcome> outcomes,
        LlmReviewContext promptContext,
        long reusedChunks
    ) {
        var aggregation = ChunkAggregation.from(outcomes);
        ReviewResult finalized = reviewMerger.mergeWithRuleReview(
            ReviewResult.completed("INFO", aggregation.findings),
            null
        );
        LlmUsageCostSnapshot snapshot = costEstimator.snapshot(settings, aggregation.usage,
            !aggregation.failureCategories.isEmpty() || aggregation.verificationSummary.partialUsage());
        return ReviewResult.completed(
            finalized.riskLevel(),
            finalized.findings(),
            null,
            null,
            null,
            !aggregation.failureCategories.isEmpty() ? LlmParseStatus.PARTIAL_FALLBACK.code() : null,
            promptBuilder.chunkedPromptSummary(
                fullDiff,
                chunks,
                finalized.findings().size(),
                finalized.riskLevel(),
                aggregation.failureCategories.size(),
                promptContext,
                aggregation.verificationSummary
            ) + (reusedChunks == 0 ? "" : "; reusedChunks=" + reusedChunks),
            aggregation.usage == null ? null : aggregation.usage.promptTokens(),
            aggregation.usage == null ? null : aggregation.usage.completionTokens(),
            aggregation.usage == null ? null : aggregation.usage.totalTokens(),
            snapshot.estimatedAmount()
        ).withCostSnapshot(snapshot).withStatusDetail(aggregation.failureDetail());
    }

    private record ChunkAggregation(List<ReviewFindingResult> findings, List<String> failureCategories,
                                    LlmCallResult usage, LlmVerificationSummary verificationSummary) {
        static ChunkAggregation from(List<LlmChunkReviewOutcome> outcomes) {
            var findings = new ArrayList<ReviewFindingResult>();
            var failures = new ArrayList<String>();
            LlmCallResult usage = null;
            var summary = LlmVerificationSummary.empty();
            for (var outcome : outcomes) {
                Objects.requireNonNull(outcome, "chunk outcome");
                if (outcome.review().findings() != null) findings.addAll(outcome.review().findings());
                if (outcome.callResult() == null) {
                    failures.add(outcome.failureCategory());
                } else {
                    usage = LlmCallResult.combine(usage, outcome.callResult());
                    summary = summary.add(outcome.verificationSummary());
                }
            }
            return new ChunkAggregation(List.copyOf(findings), List.copyOf(failures), usage, summary);
        }

        String failureDetail() {
            List<String> categories = failureCategories.stream()
                .filter(Objects::nonNull)
                .filter(category -> !category.isBlank())
                .distinct()
                .sorted()
                .toList();
            return categories.isEmpty() ? null : "llmFailureCategories=" + String.join(",", categories);
        }

    }
}
