package com.repoguard.agent.review;

import com.repoguard.agent.review.ReviewPolicySettings;
import com.repoguard.agent.entity.ReviewTask;

interface LlmReviewCaller {

    default java.util.function.Consumer<ReviewTask> incrementalReleaseCheck() { return null; }

    default ReviewResult parseReview(LlmReviewResultParser parser, String content) { return parser.parse(content); }

    default void removed(ReviewFindingResult row, LlmHighRiskVerificationDecision decision) { }

    default void recordCandidates(int parsed, int scored, int verified) { }

    LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff);

    default LlmCallResult callLlm(
        ReviewPolicySettings settings,
        ReviewTask task,
        PullRequestDiff diff,
        LlmReviewContext context
    ) {
        return callLlm(settings, task, diff);
    }

    default LlmCallResult callChunk(ReviewPolicySettings settings, ReviewTask task, PullRequestDiffChunk chunk,
        LlmReviewContext context, java.util.function.LongSupplier remaining) {
        return callLlm(settings, task, chunk.diff(), context, remaining);
    }

    default boolean supportsHighRiskVerification() {
        return false;
    }

    default LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
        LlmReviewContext context, java.util.function.LongSupplier remaining) {
        return callLlm(settings, task, diff, context);
    }

    default LlmCallResult verifyHighRisk(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
        ReviewFindingResult candidate, LlmReviewContext context, java.util.function.LongSupplier remaining) {
        return verifyHighRisk(settings, task, diff, candidate, context);
    }

    default LlmCallResult verifyHighRisk(
        ReviewPolicySettings settings,
        ReviewTask task,
        PullRequestDiff diff,
        ReviewFindingResult candidate,
        LlmReviewContext context
    ) {
        throw new UnsupportedOperationException("High-risk verification is not supported by this caller");
    }
}
