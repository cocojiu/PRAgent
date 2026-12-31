package com.repoguard.agent.worker;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.review.PullRequestDiff;
import com.repoguard.agent.review.RepositorySuppressionService;
import com.repoguard.agent.review.ReviewResult;
import java.time.LocalDateTime;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ReviewSuppressionPersistenceTest {

    @Test
    void onlyWinningTerminalWriteCanRecordHitsForAnAttempt() {
        var terminal = mock(ReviewExecutionTaskTerminalWriter.class);
        var suppressions = mock(RepositorySuppressionService.class);
        var writer = new ReviewExecutionResultWriter(terminal, mock(ChangedFileReplacementService.class),
            mock(ReviewFindingReplacementService.class), mock(ReviewExecutionTimelineRecorder.class),
            mock(ReviewExecutionMetricsRecorder.class), mock(ReviewExecutionCacheInvalidator.class), suppressions);
        var task = new ReviewTask();
        task.setId(45L);
        task.setCurrentAttemptId(21L);
        var diff = new PullRequestDiff("owner", "repo", 1, java.util.List.of());
        var result = mock(ReviewResult.class);
        when(result.suppressionHits()).thenReturn(Set.of(4L, 5L));
        LocalDateTime start = LocalDateTime.now();
        when(terminal.applyCompleted(task, result, start, "claim"))
            .thenReturn(new ReviewExecutionTaskTerminalWriter.CompletedTaskWrite(start.plusSeconds(1), false))
            .thenThrow(new ReviewTaskClaimLostException());
        writer.applyCompleted(task, diff, result, start, "claim", 21L);
        assertThatThrownBy(() -> writer.applyCompleted(task, diff, result, start, "claim", 21L))
            .isInstanceOf(ReviewTaskClaimLostException.class);
        verify(suppressions, times(1)).recordHits(task, Set.of(4L, 5L));
    }
}
