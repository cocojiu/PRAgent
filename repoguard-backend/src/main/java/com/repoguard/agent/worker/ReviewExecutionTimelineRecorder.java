package com.repoguard.agent.worker;

import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.github.GithubPullRequestHeadChangedException;
import com.repoguard.agent.review.ReviewResult;
import com.repoguard.agent.review.execution.ReviewAttemptStageDurations;
import com.repoguard.agent.timeline.ReviewTimelineAppender;
import com.repoguard.agent.timeline.ReviewTimelineStatus;
import java.time.LocalDateTime;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
record ReviewExecutionTimelineRecorder(
    ReviewTimelineAppender timelineAppender,
    ReviewExecutionTimelineLabelFormatter labelFormatter
) {
    ReviewExecutionTimelineRecorder {
        Objects.requireNonNull(timelineAppender, "timelineAppender");
        Objects.requireNonNull(labelFormatter, "labelFormatter");
    }

    void reviewStarted(ReviewTask task, LocalDateTime eventTime) {
        timelineAppender.append(task.getId(), "Review started", eventTime, ReviewTimelineStatus.CURRENT, 2);
    }

    void diffFetched(ReviewTask task, LocalDateTime eventTime, String coverage) {
        timelineAppender.append(task.getId(), coverage, eventTime, ReviewTimelineStatus.DONE, 3);
    }

    void reviewGenerated(ReviewTask task, ReviewResult reviewResult, LocalDateTime eventTime) {
        appendTimings(task, eventTime);
        timelineAppender.append(task.getId(), labelFormatter.reviewGenerated(reviewResult), eventTime, ReviewTimelineStatus.DONE, 4);
    }

    void reviewTerminal(ReviewTask task, boolean humanReviewRequired, LocalDateTime eventTime) {
        timelineAppender.append(
            task.getId(),
            labelFormatter.reviewTerminal(humanReviewRequired),
            eventTime,
            humanReviewRequired ? ReviewTimelineStatus.CURRENT : ReviewTimelineStatus.DONE,
            5
        );
    }

    void reviewFailed(ReviewTask task, RuntimeException ex, LocalDateTime eventTime) {
        appendTimings(task, eventTime);
        timelineAppender.append(task.getId(), labelFormatter.reviewFailed(ex), eventTime, ReviewTimelineStatus.FAILED, 5);
    }

    private void appendTimings(ReviewTask task, LocalDateTime eventTime) {
        String summary = ReviewAttemptStageDurations.summary();
        if (summary != null) timelineAppender.append(task.getId(), summary, eventTime, ReviewTimelineStatus.DONE);
    }

    void reviewSuperseded(
        ReviewTask task,
        GithubPullRequestHeadChangedException ex,
        LocalDateTime eventTime
    ) {
        timelineAppender.append(
            task.getId(),
            labelFormatter.reviewSuperseded(ex),
            eventTime,
            ReviewTimelineStatus.DONE,
            5
        );
    }
}
