package com.repoguard.agent.worker;

import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.review.PullRequestDiff;
import com.repoguard.agent.review.ReviewResult;
import com.repoguard.agent.review.RepositorySuppressionService;
import java.time.LocalDateTime;
import org.springframework.stereotype.Component;

@Component
record ReviewExecutionResultWriter(
    ReviewExecutionTaskTerminalWriter taskTerminalWriter,
    ChangedFileReplacementService changedFileReplacementService,
    ReviewFindingReplacementService findingReplacementService,
    ReviewExecutionTimelineRecorder timelineRecorder,
    ReviewExecutionMetricsRecorder metricsRecorder,
    ReviewExecutionCacheInvalidator cacheInvalidator,
    RepositorySuppressionService suppressions
) {

    WriteResult applyCompleted(
        ReviewTask task,
        PullRequestDiff diff,
        ReviewResult reviewResult,
        LocalDateTime startedAt,
        String claimId
    ) {
        return applyCompleted(task, diff, reviewResult, startedAt, claimId, null);
    }

    WriteResult applyCompleted(
        ReviewTask task,
        PullRequestDiff diff,
        ReviewResult reviewResult,
        LocalDateTime startedAt,
        String claimId,
        Long attemptId
    ) {
        ReviewExecutionTaskTerminalWriter.CompletedTaskWrite taskWrite =
            taskTerminalWriter.applyCompleted(task, reviewResult, startedAt, claimId);
        changedFileReplacementService.replace(task.getId(), attemptId, diff);
        timelineRecorder.diffFetched(task, taskWrite.finishedAt(), diff.truncation().coverageLabel());
        int findingCount = findingReplacementService.replace(task.getId(), attemptId, reviewResult);
        // The terminal claim/attempt update above gates these writes in the same transaction.
        if (!reviewResult.suppressionHits().isEmpty()) {
            suppressions.recordHits(task, reviewResult.suppressionHits());
        }
        timelineRecorder.reviewGenerated(task, reviewResult, taskWrite.finishedAt());
        timelineRecorder.reviewTerminal(task, taskWrite.humanReviewRequired(), taskWrite.finishedAt());
        metricsRecorder.recordCompleted(reviewResult, startedAt, taskWrite.finishedAt());
        cacheInvalidator.reviewTaskChanged(task);
        return new WriteResult(findingCount, taskWrite.humanReviewRequired(), taskWrite.finishedAt());
    }

    record WriteResult(int findingCount, boolean humanReviewRequired, LocalDateTime finishedAt) {
    }
}
