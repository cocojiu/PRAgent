package com.repoguard.agent.review;

import com.repoguard.agent.review.ReviewPolicySettings;
import com.repoguard.agent.entity.ReviewTask;

record ReviewPipelineContext(
    ReviewTask task,
    PullRequestDiff diff,
    ReviewPolicySettings settings,
    String promptSummary,
    long startedAtNanos,
    LlmReviewCaller llmReviewCaller,
    LlmReviewContext promptContext,
    ReviewDeadline deadline,
    PullRequestReviewer.PendingReuse pending
) {
    ReviewPipelineContext(ReviewTask task, PullRequestDiff diff, ReviewPolicySettings settings, String promptSummary,
        long startedAtNanos, LlmReviewCaller caller, LlmReviewContext prompt, ReviewDeadline deadline) {
        this(task, diff, settings, promptSummary, startedAtNanos, caller, prompt, deadline,
            PullRequestReviewer.PendingReuse.current());
    }

    ReviewPipelineContext(ReviewTask task, PullRequestDiff diff, ReviewPolicySettings settings, String promptSummary,
        long startedAtNanos, LlmReviewCaller caller, LlmReviewContext prompt) {
        this(task, diff, settings, promptSummary, startedAtNanos, caller, prompt, null);
    }

    ReviewPipelineContext(ReviewTask task, PullRequestDiff diff, ReviewPolicySettings settings, String promptSummary,
        long startedAtNanos, LlmReviewCaller caller) {
        this(task, diff, settings, promptSummary, startedAtNanos, caller, LlmReviewContext.legacy(), null);
    }

    ReviewPipelineContext {
        promptContext = promptContext == null ? LlmReviewContext.legacy() : promptContext;
    }
}
