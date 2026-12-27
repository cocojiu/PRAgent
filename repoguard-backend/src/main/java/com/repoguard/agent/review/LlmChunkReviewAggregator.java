package com.repoguard.agent.review;

import com.repoguard.agent.review.ReviewPolicySettings;
import com.repoguard.agent.observability.LogContext;
import com.repoguard.agent.observability.RepoGuardMetrics;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

class LlmChunkReviewAggregator {

    static final String CHUNK_PARTIAL_FAILURE_CATEGORY =
        LlmChunkReviewFallbackHandler.CHUNK_PARTIAL_FAILURE_CATEGORY;
    static final String BUDGET_EXHAUSTED_CATEGORY = LlmChunkReviewScheduler.BUDGET_EXHAUSTED_CATEGORY;
    static final String CHUNK_LIMIT_EXCEEDED_CATEGORY = LlmChunkReviewScheduler.CHUNK_LIMIT_EXCEEDED_CATEGORY;
    static final String EXECUTOR_REJECTED_CATEGORY = LlmChunkReviewScheduler.EXECUTOR_REJECTED_CATEGORY;

    private final LlmReviewQualityScorer qualityScorer;
    private final LlmChunkReviewScheduler chunkReviewScheduler;
    private final LlmChunkReviewFallbackHandler fallbackHandler;
    private final LlmChunkReviewResultAggregator resultAggregator;
    private final LlmHighRiskVerificationService verificationService;

    LlmChunkReviewAggregator(
        LlmReviewPromptBuilder promptBuilder,
        LlmRuleReviewMerger reviewMerger,
        LlmReviewQualityScorer qualityScorer,
        LlmReviewCostEstimator costEstimator,
        RepoGuardMetrics metrics,
        Executor chunkExecutor,
        int maxTotalChunks,
        int maxInFlightChunks
    ) {
        this(
            promptBuilder, reviewMerger, qualityScorer, costEstimator, metrics, chunkExecutor, maxTotalChunks,
            maxInFlightChunks, LlmHighRiskVerificationService.defaults()
        );
    }

    LlmChunkReviewAggregator(
        LlmReviewPromptBuilder promptBuilder,
        LlmRuleReviewMerger reviewMerger,
        LlmReviewQualityScorer qualityScorer,
        LlmReviewCostEstimator costEstimator,
        RepoGuardMetrics metrics,
        Executor chunkExecutor,
        int maxTotalChunks,
        int maxInFlightChunks,
        LlmHighRiskVerificationService verificationService
    ) {
        LlmReviewPromptBuilder requiredPromptBuilder = Objects.requireNonNull(promptBuilder, "promptBuilder");
        LlmRuleReviewMerger requiredReviewMerger = Objects.requireNonNull(reviewMerger, "reviewMerger");
        this.qualityScorer = Objects.requireNonNull(qualityScorer, "qualityScorer");
        this.verificationService = Objects.requireNonNull(verificationService, "verificationService");
        LlmReviewCostEstimator requiredCostEstimator = Objects.requireNonNull(costEstimator, "costEstimator");
        RepoGuardMetrics requiredMetrics = Objects.requireNonNull(metrics, "metrics");
        this.chunkReviewScheduler = new LlmChunkReviewScheduler(
            chunkExecutor,
            maxTotalChunks,
            maxInFlightChunks
        );
        this.fallbackHandler = new LlmChunkReviewFallbackHandler(requiredMetrics);
        this.resultAggregator = new LlmChunkReviewResultAggregator(
            requiredPromptBuilder,
            requiredReviewMerger,
            requiredCostEstimator
        );
    }

    LlmHighRiskVerificationOutcome scoreAndVerify(ReviewPipelineContext context, PullRequestDiff slice,
        PullRequestDiff fullDiff, ReviewResult raw, ReviewBudget budget) {
        var scored = qualityScorer.score(raw, slice, context.promptContext());
        var verified = verificationService.verify(context, fullDiff, scored, budget);
        context.llmReviewCaller().recordCandidates(raw.findings() == null ? 0 : raw.findings().size(),
            scored.findings().size(), verified.review().findings().size());
        return verified;
    }

    ReviewResult aggregate(
        ReviewPipelineContext context,
        PullRequestDiff fullDiff,
        List<PullRequestDiffChunk> chunks,
        LlmReviewResultParser reviewResultParser,
        ReviewBudget budget
    ) {
        ReviewPolicySettings settings = context.settings();
        String traceId = LogContext.currentTraceId();
        List<ScoredChunk> scored = chunkReviewScheduler.schedule(
            chunks,
            budget,
            chunk -> reviewChunk(context, settings, chunk, reviewResultParser, traceId, budget),
            this::fallback
        );
        List<LlmChunkReviewOutcome> outcomes = verifyChunks(context, fullDiff, scored, budget);
        return resultAggregator.aggregate(
            settings,
            fullDiff,
            chunks,
            outcomes,
            context.promptContext()
        );
    }

    private record ScoredChunk(LlmChunkReviewOutcome outcome, int parsedCount) {}

    private ScoredChunk fallback(PullRequestDiffChunk chunk, String category, RuntimeException failure) {
        return new ScoredChunk(fallbackHandler.fallback(chunk, category, failure), 0);
    }

    private List<LlmChunkReviewOutcome> verifyChunks(ReviewPipelineContext context, PullRequestDiff fullDiff,
                                                     List<ScoredChunk> scored, ReviewBudget budget) {
        var reviews = scored.stream().map(ScoredChunk::outcome)
            .filter(outcome -> outcome.callResult() != null).map(LlmChunkReviewOutcome::review).toList();
        if (reviews.isEmpty()) return scored.stream().map(ScoredChunk::outcome).toList();
        var verified = verificationService.verifyBatch(context, fullDiff, reviews, budget).iterator();
        var outcomes = new ArrayList<LlmChunkReviewOutcome>(scored.size());
        for (var chunk : scored) {
            var outcome = chunk.outcome();
            if (outcome.callResult() == null) {
                outcomes.add(outcome);
                continue;
            }
            var result = verified.next();
            context.llmReviewCaller().recordCandidates(chunk.parsedCount(), outcome.review().findings().size(),
                result.review().findings().size());
            outcomes.add(LlmChunkReviewOutcome.llm(result.review(),
                LlmCallResult.combine(outcome.callResult(), result.verificationUsage()), result.summary()));
        }
        return outcomes;
    }

    private ScoredChunk reviewChunk(
        ReviewPipelineContext context, ReviewPolicySettings settings,
        PullRequestDiffChunk chunk,
        LlmReviewResultParser reviewResultParser,
        String traceId,
        ReviewBudget budget
    ) {
        try (LogContext.Scope _ = LogContext.withReviewTask(context.task(), traceId)) {
            // A queued chunk may only reach a worker after its deadline.
            if (budget.exhausted()) {
                return fallback(chunk, BUDGET_EXHAUSTED_CATEGORY, null);
            }
            try {
                LlmCallResult callResult = context.llmReviewCaller().callChunk(
                    settings,
                    context.task(),
                    chunk,
                    context.promptContext(),
                    budget::remainingNanos
                );
                var raw = context.llmReviewCaller().parseReview(reviewResultParser, callResult.content());
                var scored = qualityScorer.score(raw, chunk.diff(), context.promptContext());
                return new ScoredChunk(LlmChunkReviewOutcome.llm(scored, callResult),
                    raw.findings() == null ? 0 : raw.findings().size());
            } catch (RuntimeException ex) {
                if (ex instanceof LlmEvaluationBudget.BudgetExceededException) {
                    throw ex;
                }
                return fallback(chunk, fallbackHandler.category(ex), ex);
            }
        }
    }
}
