package com.repoguard.agent.review;

import com.repoguard.agent.entity.ReviewTask;
import java.util.Objects;

/** Routes evaluation-only review and verification calls through a shared hard budget. */
final class LlmEvaluationReviewCaller implements LlmReviewCaller {
    private final LlmPullRequestReviewer reviewer;
    private final LlmReviewPromptBuilder promptBuilder;
    private final LlmEvaluationBudget budget;
    // One caller per sample. Parallel chunks share only this sample's counters.
    private LlmCallResult recorded;
    private volatile boolean chunkTruncated;

    private void requireUsableSample() {
        if (chunkTruncated) throw new com.repoguard.agent.external.ExternalCallException(
            "LLM", "llm_skipped_after_truncation", false, null, "diagnostic chunk truncated", null);
    }

    synchronized void recordUsage(LlmCallResult usage) {
        if (usage == null) return;
        Integer prompt = usage.promptTokens();
        Integer output = usage.completionTokens();
        boolean split = prompt != null && output != null && prompt >= 0 && output >= 0;
        long sum = split ? (long) prompt + output : 0;
        long total = Math.max(sum, usage.totalTokens() == null ? 0 : usage.totalTokens());
        if (total <= 0 || total > Integer.MAX_VALUE) return;
        boolean priced = split && sum == total;
        recorded = LlmCallResult.combine(recorded, new LlmCallResult("", priced ? prompt : null,
            priced ? output : null, (int) total, usage.structuredOutputStatus(),
            priced ? usage.cachedInputTokens() : null, usage.usageSource()));
    }

    synchronized void captureUsage(LlmEvaluationBudget.BudgetExceededException ex, ReviewPolicySettings settings) {
        if (recorded != null && recorded.totalTokens() != null)
            ex.capture(recorded.totalTokens(), new LlmReviewCostEstimator().snapshot(settings, recorded, true));
    }

    synchronized ReviewResult withRecordedUsage(ReviewResult result, ReviewPolicySettings settings) {
        if (recorded == null || recorded.totalTokens() == null
            || (result.llmTotalTokens() != null && result.llmTotalTokens() >= recorded.totalTokens())) {
            return result;
        }
        // Replace a partial aggregate instead of adding already counted successful calls twice.
        var snapshot = new LlmReviewCostEstimator().snapshot(settings, recorded, true);
        return new ReviewResult(result.riskLevel(), result.llmStatus(), result.statusDetail(), result.findings(),
            result.llmProvider(), result.llmModel(), result.llmDurationMs(), result.llmParseStatus(),
            result.llmPromptSummary(), recorded.promptTokens(), recorded.completionTokens(), recorded.totalTokens(),
            snapshot.estimatedAmount(), result.executionProvenance(), snapshot);
    }

    private final boolean compact, extended;
    private final LlmPullRequestReviewer.TruncationListener limits;

    @Override public ReviewResult parseReview(LlmReviewResultParser parser, String content) {
        return limits == null ? parser.parse(content) : parser.parse(content, limits::input);
    }

    @Override public void removed(ReviewFindingResult row, LlmHighRiskVerificationDecision decision) {
        if (limits != null) limits.removed(row, decision.verdict() == LlmHighRiskVerificationDecision.Verdict.REJECTED,
            decision.evidenceSupported(), decision.preconditionsSatisfied(), decision.addedLineValid(), decision.protectionPresent());
    }

    @Override public void recordCandidates(int parsed, int scored, int verified) {
        if (limits != null) limits.candidates(parsed, scored, verified);
    }

    LlmEvaluationReviewCaller(LlmPullRequestReviewer reviewer, LlmReviewPromptBuilder promptBuilder,
        LlmEvaluationBudget budget) {
        this(reviewer, promptBuilder, budget, false, false, null);
    }

    LlmEvaluationReviewCaller(LlmPullRequestReviewer reviewer, LlmReviewPromptBuilder promptBuilder,
        LlmEvaluationBudget budget, boolean compact, boolean extended, LlmPullRequestReviewer.TruncationListener limits) {
        this.extended = extended;
        this.compact = compact;
        this.limits = limits;
        this.reviewer = Objects.requireNonNull(reviewer, "reviewer");
        this.promptBuilder = Objects.requireNonNull(promptBuilder, "promptBuilder");
        this.budget = Objects.requireNonNull(budget, "budget");
    }

    private LlmChatTransport.UsageSink capture(String stage, PullRequestDiffChunk chunk) {
        return (usage, reason, limit, thinking) -> {
            if (limits != null && reason != null && chunk != null) chunkTruncated = true;
            recordUsage(usage);
            if (limits != null && reason != null)
                limits.record(stage, reason, limit, thinking, usage.completionTokens(), usage.promptTokens(),
                    chunk == null ? null : chunk.index(), chunk == null ? null : chunk.total(),
                    chunk == null ? null : chunk.additions() + chunk.deletions(), chunk == null ? null : chunk.diff());
        };
    }

    static ReviewPolicySettings settings(ReviewPolicySettings configured, String provider, String model) {
        if (!configured.enabled() || !configured.readyForLlmReview()) {
            throw new IllegalStateException("LLM 评估运行需要已启用且配置完整的模型服务");
        }
        if (provider == null || provider.isBlank() || model == null || model.isBlank()
            || !provider.trim().equalsIgnoreCase(configured.llmProvider())) {
            throw new IllegalArgumentException("评估版本与当前 LLM 配置不一致");
        }
        return configured.withModel(model.trim());
    }

    @Override
    public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff) {
        return callLlm(settings, task, diff, promptBuilder.buildContext(diff));
    }

    @Override
    public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
        LlmReviewContext context) {
        return callLlm(settings, task, diff, context, () -> Long.MAX_VALUE);
    }

    @Override
    public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
        LlmReviewContext context, java.util.function.LongSupplier remaining) {
        return reviewer.reviewChat(settings, task, promptBuilder.buildPrompt(task, diff, context, compact),
            remaining, budget, capture("REVIEW", null));
    }

    @Override
    public LlmCallResult callChunk(ReviewPolicySettings settings, ReviewTask task, PullRequestDiffChunk chunk,
        LlmReviewContext context, java.util.function.LongSupplier remaining) {
        requireUsableSample();
        String prompt = promptBuilder.buildPrompt(task, chunk.diff(), context, compact);
        var sink = capture("CHUNK", chunk);
        return extended ? reviewer.extendedChunkChat(settings, task, prompt, remaining, budget, sink)
            : reviewer.reviewChat(settings, task, prompt, remaining, budget, sink);
    }

    @Override
    public boolean supportsHighRiskVerification() {
        return true;
    }

    @Override
    public LlmCallResult verifyHighRisk(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
        ReviewFindingResult candidate, LlmReviewContext context) {
        return verifyHighRisk(settings, task, diff, candidate, context, () -> Long.MAX_VALUE);
    }

    @Override
    public LlmCallResult verifyHighRisk(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
        ReviewFindingResult candidate, LlmReviewContext context, java.util.function.LongSupplier remaining) {
        requireUsableSample();
        return reviewer.verificationChat(settings, task, diff, candidate, context, remaining, budget, capture("VERIFICATION", null));
    }
}
