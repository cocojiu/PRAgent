package com.repoguard.agent.review;
import com.repoguard.agent.dto.LlmUsageCostSnapshot;

import com.repoguard.agent.review.ReviewPolicySettings;
import com.repoguard.agent.external.ExternalCallException;
import com.repoguard.agent.observability.RepoGuardMetrics;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

@Component
class LlmReviewPipeline {

    private static final Logger LOGGER = LoggerFactory.getLogger(LlmReviewPipeline.class);

    private final List<ReviewPipelineStage> stages;
    private final FallbackPolicy fallbackPolicy;
    private final ReviewStrategyEnforcementGate strategyEnforcementGate =
        new ReviewStrategyEnforcementGate();

    LlmReviewPipeline(
        RuleBasedPullRequestReviewer ruleBasedReviewer,
        LlmReviewPromptBuilder promptBuilder,
        LlmRuleReviewMerger reviewMerger,
        LlmReviewQualityScorer qualityScorer,
        LlmReviewCostEstimator costEstimator,
        LlmReviewResultParser reviewResultParser,
        RepoGuardMetrics metrics,
        LlmFallbackReasonClassifier fallbackReasonClassifier,
        PullRequestDiffChunker diffChunker,
        @Qualifier(LlmChunkReviewExecutorConfig.LLM_CHUNK_REVIEW_EXECUTOR) Executor llmChunkExecutor,
        ReviewPipelineBudgetProperties budgetProperties
    ) {
        this(
            ruleBasedReviewer,
            promptBuilder,
            reviewMerger,
            qualityScorer,
            costEstimator,
            reviewResultParser,
            metrics,
            fallbackReasonClassifier,
            diffChunker,
            llmChunkExecutor,
            budgetProperties,
            LlmHighRiskVerificationService.defaults()
        );
    }

    @Autowired
    LlmReviewPipeline(
        RuleBasedPullRequestReviewer ruleBasedReviewer,
        LlmReviewPromptBuilder promptBuilder,
        LlmRuleReviewMerger reviewMerger,
        LlmReviewQualityScorer qualityScorer,
        LlmReviewCostEstimator costEstimator,
        LlmReviewResultParser reviewResultParser,
        RepoGuardMetrics metrics,
        LlmFallbackReasonClassifier fallbackReasonClassifier,
        PullRequestDiffChunker diffChunker,
        @Qualifier(LlmChunkReviewExecutorConfig.LLM_CHUNK_REVIEW_EXECUTOR) Executor llmChunkExecutor,
        ReviewPipelineBudgetProperties budgetProperties,
        LlmHighRiskVerificationService verificationService
    ) {
        ReviewPipelineBudgetProperties pipelineProperties = Objects.requireNonNull(
            budgetProperties,
            "budgetProperties"
        );
        Duration pipelineBudget = Duration.ofMillis(pipelineProperties.getBudgetMs());
        Objects.requireNonNull(ruleBasedReviewer, "ruleBasedReviewer");
        Objects.requireNonNull(promptBuilder, "promptBuilder");
        Objects.requireNonNull(reviewMerger, "reviewMerger");
        Objects.requireNonNull(qualityScorer, "qualityScorer");
        Objects.requireNonNull(costEstimator, "costEstimator");
        Objects.requireNonNull(fallbackReasonClassifier, "fallbackReasonClassifier");
        Objects.requireNonNull(reviewResultParser, "reviewResultParser");
        Objects.requireNonNull(metrics, "metrics");
        Objects.requireNonNull(llmChunkExecutor, "llmChunkExecutor");
        Objects.requireNonNull(verificationService, "verificationService");
        this.fallbackPolicy = new FallbackPolicy(ruleBasedReviewer, metrics, fallbackReasonClassifier);
        var chunkReviewAggregator = new LlmChunkReviewAggregator(
            promptBuilder,
            reviewMerger,
            qualityScorer,
            costEstimator,
            metrics,
            llmChunkExecutor,
            pipelineProperties.getMaxTotalChunks(),
            pipelineProperties.getMaxInFlightChunks(),
            verificationService
        );
        this.stages = List.of(
            new LlmReadinessStage(fallbackPolicy),
            new LlmExecutionStage(Objects.requireNonNull(diffChunker, "diffChunker"), promptBuilder,
                qualityScorer, costEstimator, reviewResultParser, verificationService, chunkReviewAggregator,
                pipelineBudget, llmChunkExecutor),
            new RuleMergeStage(reviewMerger, fallbackPolicy)
        );
    }

    ReviewResult execute(ReviewPipelineContext context) {
        ReviewPipelineState state = ReviewPipelineState.started(context);
        try {
            for (ReviewPipelineStage stage : stages) {
                if (state.completed()) {
                    return applyStrategyEnforcement(context, state.result());
                }
                state = stage.apply(state);
            }
            return applyStrategyEnforcement(context, state.result());
        } catch (RuntimeException ex) {
            if (ex instanceof LlmEvaluationBudget.BudgetExceededException) {
                throw ex;
            }
            if (context.deadline() != null && context.deadline().exhausted()) {
                return applyStrategyEnforcement(
                    context,
                    fallbackPolicy.fallbackReview(
                        context,
                        ReviewBudgetExceededException.CATEGORY,
                        ReviewBudgetExceededException.CATEGORY + ":llm"
                    )
                );
            }
            ReviewPolicySettings settings = context.settings();
            if (settings != null && Boolean.TRUE.equals(settings.fallbackToRules())) {
                return applyStrategyEnforcement(context, fallbackPolicy.fallbackReview(context, ex));
            }
            throw ex;
        }
    }

    private ReviewResult applyStrategyEnforcement(ReviewPipelineContext context, ReviewResult result) {
        ReviewPolicySettings settings = context.settings();
        ReviewStrategyRelease release = settings == null ? null : settings.strategyRelease();
        return strategyEnforcementGate.apply(result, release);
    }

    private record LlmReadinessStage(FallbackPolicy fallback) implements ReviewPipelineStage {
        @Override
        public ReviewPipelineState apply(ReviewPipelineState state) {
            if (isLlmReady(state.context().settings())) {
                return state;
            }
            return state.complete(fallback.fallbackReview(state.context(), "LLM config is incomplete"));
        }
    }

    private record LlmExecutionStage(PullRequestDiffChunker diffChunker, LlmReviewPromptBuilder promptBuilder,
        LlmReviewQualityScorer qualityScorer, LlmReviewCostEstimator costEstimator,
        LlmReviewResultParser reviewResultParser, LlmHighRiskVerificationService verificationService,
        LlmChunkReviewAggregator chunkReviewAggregator, Duration pipelineBudget, Executor llmChunkExecutor)
        implements ReviewPipelineStage {

        @Override
        public ReviewPipelineState apply(ReviewPipelineState state) {
            return state.withLlmReview(reviewWithOptionalChunks(state.context()));
        }

        private ReviewResult reviewWithOptionalChunks(ReviewPipelineContext context) {
            ReviewPolicySettings settings = context.settings();
            PullRequestDiff diff = context.diff();
            ReviewBudget budget = ReviewBudget.boundedBy(
                context.startedAtNanos(),
                pipelineBudget,
                context.deadline()
            );
            List<PullRequestDiffChunk> chunks = diffChunker.chunk(diff, settings);
            if (chunks.size() == 1) {
                LlmCallResult callResult = callSingleChunk(context, settings, diff, budget);
                ReviewResult parsed = qualityScorer.score(
                    reviewResultParser.parse(callResult.content()),
                    diff,
                    context.promptContext()
                );
                LlmHighRiskVerificationOutcome verified = verificationService.verify(
                    context,
                    diff,
                    parsed,
                    budget
                );
                LlmCallResult completeUsage = LlmCallResult.combine(callResult, verified.verificationUsage());
                LlmUsageCostSnapshot snapshot = costEstimator.snapshot(settings, completeUsage, false);
                return ReviewResult.completed(
                    verified.review().riskLevel(),
                    verified.review().findings(),
                    null,
                    null,
                    null,
                    null,
                    promptBuilder.promptSummary(diff, context.promptContext())
                        + promptBuilder.verificationSummary(verified.summary()),
                    completeUsage.promptTokens(),
                    completeUsage.completionTokens(),
                    completeUsage.totalTokens(),
                    snapshot.estimatedAmount()
                ).withCostSnapshot(snapshot);
            }

            return chunkReviewAggregator.aggregate(
                context,
                diff,
                chunks,
                reviewResultParser,
                budget
            );
        }

        private LlmCallResult callSingleChunk(
            ReviewPipelineContext context,
            ReviewPolicySettings settings,
            PullRequestDiff diff,
            ReviewBudget budget
        ) {
            if (budget.exhausted()) {
                throw pipelineUnavailable(
                    LlmChunkReviewAggregator.BUDGET_EXHAUSTED_CATEGORY,
                    "pipeline budget exhausted before the LLM call started",
                    null
                );
            }
            FutureTask<LlmCallResult> call = new FutureTask<>(
                () -> context.llmReviewCaller().callLlm(
                    settings,
                    context.task(),
                    diff,
                    context.promptContext(),
                    budget::remainingNanos
                )
            );
            try {
                llmChunkExecutor.execute(call);
            } catch (RejectedExecutionException ex) {
                throw pipelineUnavailable(
                    LlmChunkReviewAggregator.EXECUTOR_REJECTED_CATEGORY,
                    "LLM executor rejected the single chunk",
                    ex
                );
            }

            long remainingNanos = budget.remainingNanos();
            if (remainingNanos <= 0) {
                call.cancel(true);
                throw pipelineUnavailable(
                    LlmChunkReviewAggregator.BUDGET_EXHAUSTED_CATEGORY,
                    "pipeline budget exhausted while the LLM call was queued",
                    null
                );
            }
            try {
                return call.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException ex) {
                call.cancel(true);
                throw pipelineUnavailable(
                    LlmChunkReviewAggregator.BUDGET_EXHAUSTED_CATEGORY,
                    "pipeline budget exhausted while waiting for the LLM call",
                    ex
                );
            } catch (ExecutionException ex) {
                throw ex.getCause() instanceof RuntimeException cause ? cause : new CompletionException(ex.getCause());
            } catch (InterruptedException ex) {
                call.cancel(true);
                Thread.currentThread().interrupt();
                throw new CompletionException(ex);
            }
        }

        private ExternalCallException pipelineUnavailable(String category, String detail, Throwable cause) {
            return new ExternalCallException("LLM", category, true, null, detail, cause);
        }

    }

    private record RuleMergeStage(LlmRuleReviewMerger reviewMerger, FallbackPolicy fallback) implements ReviewPipelineStage {
        @Override
        public ReviewPipelineState apply(ReviewPipelineState state) {
            ReviewPipelineContext context = state.context();
            if (context.deadline() != null && context.deadline().exhausted()) {
                return state.complete(state.llmReview().withIncompleteInput(
                    ReviewBudgetExceededException.CATEGORY + ":rule_scan",
                    "executionBudgetExceededStage=rule_scan"
                ));
            }
            ReviewResult ruleReview = fallback.ruleReview(context);
            ReviewResult parsed = state.llmReview();
            ReviewResult merged = reviewMerger.mergeWithRuleReview(parsed, ruleReview);
            ReviewPolicySettings settings = context.settings();
            ReviewResult completed = ReviewResult.completed(
                merged.riskLevel(),
                merged.findings(),
                settings.llmProvider(),
                settings.modelName(),
                elapsedMillis(context.startedAtNanos()),
                parsed.llmParseStatus() == null ? LlmParseStatus.PARSED.code() : parsed.llmParseStatus(),
                reviewMerger.hybridPromptSummary(
                    parsed.llmPromptSummary() == null ? context.promptSummary() : parsed.llmPromptSummary(),
                    ruleReview,
                    merged
                ),
                parsed.llmPromptTokens(),
                parsed.llmCompletionTokens(),
                parsed.llmTotalTokens(),
                parsed.llmEstimatedCost(),
                ReviewExecutionProvenance.from(settings.strategyRelease())
            ).withCostSnapshot(parsed.costSnapshot()).withStatusDetail(parsed.statusDetail());
            if (ruleReview.statusDetail() != null
                && ruleReview.statusDetail().contains(ReviewBudgetExceededException.CATEGORY)) {
                completed = completed.withIncompleteInput(
                    ruleReview.statusDetail(),
                    "executionBudgetExceededStage=rule_scan"
                );
            }
            return state.withRuleReview(ruleReview).complete(completed);
        }
    }

    private record FallbackPolicy(RuleBasedPullRequestReviewer ruleBasedReviewer, RepoGuardMetrics metrics,
        LlmFallbackReasonClassifier fallbackReasonClassifier) {
        private ReviewResult fallbackReview(ReviewPipelineContext context, RuntimeException failure) {
            if (failure instanceof ExternalCallException) {
                LOGGER.warn(
                    "LLM review fell back to rules taskId={} operation=llm_review result=fallback exceptionType={} reason={}",
                    taskId(context),
                    failure.getClass().getName(),
                    failure.getMessage()
                );
            } else {
                LOGGER.error(
                    "LLM review failed with internal error taskId={} operation=llm_review result=fallback exceptionType={}",
                    taskId(context),
                    failure.getClass().getName(),
                    failure
                );
            }
            return fallbackReview(
                context,
                fallbackReasonClassifier.category(failure),
                fallbackReasonClassifier.normalizeReason(failure)
            );
        }

        private ReviewResult fallbackReview(ReviewPipelineContext context, String reason) {
            return fallbackReview(
                context,
                fallbackReasonClassifier.category(reason),
                fallbackReasonClassifier.normalizeReason(reason)
            );
        }

        private ReviewResult fallbackReview(ReviewPipelineContext context, String category, String reason) {
            metrics.llmFallback(category);
            ReviewResult fallback = ruleReview(context);
            ReviewPolicySettings settings = context.settings();
            return ReviewResult.fallback(
                fallback.riskLevel(),
                context.task() != null && "EVALUATION".equals(context.task().getSource())
                    ? "llmFailureCategories=" + category : reason,
                fallback.findings(),
                settings == null ? null : settings.llmProvider(),
                settings == null ? null : settings.modelName(),
                elapsedMillis(context.startedAtNanos()),
                context.promptSummary(),
                ReviewExecutionProvenance.from(settings == null ? null : settings.strategyRelease())
            );
        }

        private Long taskId(ReviewPipelineContext context) {
            return context.task() == null ? null : context.task().getId();
        }

        private ReviewResult ruleReview(ReviewPipelineContext context) {
            if (context.deadline() == null) {
                return ruleBasedReviewer.review(context.diff());
            }
            return ruleBasedReviewer.review(context.diff(), context.deadline());
        }

    }

    private static boolean isLlmReady(ReviewPolicySettings settings) {
        return settings != null && settings.exists() && settings.enabled() && settings.readyForLlmReview();
    }

    private static Integer elapsedMillis(long startedAt) {
        long elapsed = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        return elapsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) elapsed;
    }

}
