package com.repoguard.agent.worker;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.mapper.ReviewExecutionAttemptMapper;
import com.repoguard.agent.mapper.ReviewTaskMapper;
import com.repoguard.agent.messaging.ReviewTaskPublishOutboxStore;
import com.repoguard.agent.review.ReviewTaskStateMachine;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class ReviewTaskRecoveryStore {

    private final ReviewTaskMapper reviewTaskMapper;
    private final ReviewTaskStateMachine reviewTaskStateMachine;
    private final ReviewTaskClaimService claimService;
    private final ReviewTaskPublishOutboxStore outboxStore;
    private final ReviewExecutionAttemptMapper attempts;
    private final ReviewTaskCompletionApplier completion;

    ReviewTaskRecoveryStore(
        ReviewTaskMapper reviewTaskMapper,
        ReviewTaskStateMachine reviewTaskStateMachine,
        ReviewTaskClaimService claimService,
        ReviewTaskPublishOutboxStore outboxStore,
        ReviewExecutionAttemptMapper attempts,
        ReviewTaskCompletionApplier completion
    ) {
        this.reviewTaskMapper = reviewTaskMapper;
        this.reviewTaskStateMachine = Objects.requireNonNull(reviewTaskStateMachine, "reviewTaskStateMachine");
        this.claimService = Objects.requireNonNull(claimService, "claimService");
        this.outboxStore = Objects.requireNonNull(outboxStore, "outboxStore");
        this.attempts = Objects.requireNonNull(attempts, "attempts");
        this.completion = Objects.requireNonNull(completion, "completion");
    }

    @Transactional
    public boolean stopRepeatedTimeout(ReviewTask task, LocalDateTime now, LocalDateTime expiredBefore) {
        if (task.getCurrentAttemptId() == null) return false;
        var recent = attempts.selectByTaskId(task.getId(), 3);
        if (recent.size() != 3 || !task.getCurrentAttemptId().equals(recent.getFirst().getId())
            || !"RUNNING".equals(recent.getFirst().getStatus())
            || recent.stream().skip(1).anyMatch(a -> !"ABANDONED".equals(a.getStatus())
                || !"EXECUTION_LEASE_EXPIRED".equals(a.getFailureCategory()))) {
            return false;
        }
        String claim = task.getReviewClaimedBy();
        completion.applyFailed(task, recent.getFirst().getStartedAt(), now);
        task.setFailureDetailsJson(null);
        if (!claimService.writeTerminalStateIfClaimOwned(task, claim, expiredBefore)) {
            throw new ReviewTaskClaimLostException();
        }
        if (attempts.abandonRunningAttempt(task.getCurrentAttemptId(), task.getId(), claim,
            "EXECUTION_RECOVERY_EXHAUSTED", now) != 1) {
            throw new IllegalStateException("Review recovery attempt changed");
        }
        return true;
    }

    List<ReviewTask> findExpiredReviewingTasks(LocalDateTime expiredBefore, int batchSize) {
        return reviewTaskMapper.selectList(
            new QueryWrapper<ReviewTask>()
                .eq("status", reviewTaskStateMachine.statusWhenReviewing())
                .isNotNull("review_claimed_at")
                .le("review_claimed_at", expiredBefore)
                .orderByAsc("review_claimed_at")
                .last("limit " + batchSize)
        );
    }

    boolean markRequeuePendingIfClaimOwned(
        ReviewTask task,
        LocalDateTime recoveredAt,
        LocalDateTime expiredBefore,
        String recoveryReason
    ) {
        return claimService.markRequeuePendingIfClaimOwned(task, recoveredAt, expiredBefore, recoveryReason);
    }

    boolean markQueuedForRecoveryPublish(ReviewTask task, LocalDateTime queuedAt, int nextAttempt) {
        return outboxStore.markQueuedForRecoveryPublish(task, nextAttempt);
    }

    boolean markRecoveryPublishFailed(
        ReviewTask task,
        LocalDateTime failedAt,
        LocalDateTime nextRetryAt,
        String error
    ) {
        return outboxStore.markRecoveryPublishFailed(task, nextRetryAt, error);
    }
}
