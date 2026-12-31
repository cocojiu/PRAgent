package com.repoguard.agent.review;

import com.repoguard.agent.review.execution.ReviewAttemptStageDurations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Applies the chunk-count and in-flight capacity limits while preserving the
 * input order of review outcomes.
 */
final class LlmChunkReviewScheduler {

    static final String BUDGET_EXHAUSTED_CATEGORY = "budget_exhausted";
    static final String CHUNK_LIMIT_EXCEEDED_CATEGORY = "chunk_limit_exceeded";
    static final String EXECUTOR_REJECTED_CATEGORY = "executor_rejected";

    private final Executor chunkExecutor;
    private final int maxTotalChunks;
    private final int maxInFlightChunks;

    LlmChunkReviewScheduler(Executor chunkExecutor, int maxTotalChunks, int maxInFlightChunks) {
        this.chunkExecutor = Objects.requireNonNull(chunkExecutor, "chunkExecutor");
        this.maxTotalChunks = requirePositive(maxTotalChunks, "maxTotalChunks");
        this.maxInFlightChunks = requirePositive(maxInFlightChunks, "maxInFlightChunks");
    }

    <T> List<T> schedule(
        List<PullRequestDiffChunk> chunks,
        ReviewBudget budget,
        ChunkReviewer<T> reviewer,
        ChunkFallback<T> fallback
    ) {
        Objects.requireNonNull(chunks, "chunks");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(reviewer, "reviewer");
        Objects.requireNonNull(fallback, "fallback");

        List<T> outcomes = new ArrayList<>(Collections.nCopies(chunks.size(), null));
        Map<Integer, PendingChunk<T>> inFlight = new LinkedHashMap<>();
        var completed = new LinkedBlockingQueue<Integer>();
        int llmChunkLimit = Math.min(chunks.size(), maxTotalChunks);
        int nextChunkIndex = 0;
        try {
            while (true) {
                while (nextChunkIndex < llmChunkLimit && inFlight.size() < maxInFlightChunks && !budget.exhausted()) {
                    int index = nextChunkIndex++;
                    PullRequestDiffChunk chunk = chunks.get(index);
                    FutureTask<T> future = new FutureTask<>(ReviewAttemptStageDurations.capture(() -> reviewer.review(chunk))) {
                        @Override protected void done() { completed.add(index); }
                    };
                    try {
                        chunkExecutor.execute(future);
                        inFlight.put(index, new PendingChunk<>(index, chunk, future));
                    } catch (RejectedExecutionException ex) {
                        outcomes.set(index, fallback.fallback(chunk, EXECUTOR_REJECTED_CATEGORY, ex));
                    }
                }
                if (inFlight.isEmpty()) break;
                Integer index = completed.poll(budget.remainingNanos(), TimeUnit.NANOSECONDS);
                if (index == null) {
                    harvestCompletedAndCancelRemaining(inFlight, outcomes, fallback);
                    break;
                }
                outcomes.set(index, completedOutcome(inFlight.remove(index), fallback));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CompletionException(ex);
        } finally {
            for (PendingChunk<T> pending : inFlight.values()) pending.future().cancel(true);
        }

        fillFallbacks(
            chunks,
            outcomes,
            nextChunkIndex,
            llmChunkLimit,
            BUDGET_EXHAUSTED_CATEGORY,
            fallback
        );
        fillFallbacks(
            chunks,
            outcomes,
            llmChunkLimit,
            chunks.size(),
            CHUNK_LIMIT_EXCEEDED_CATEGORY,
            fallback
        );
        return outcomes;
    }

    private <T> void harvestCompletedAndCancelRemaining(
        Map<Integer, PendingChunk<T>> inFlight,
        List<T> outcomes,
        ChunkFallback<T> fallback
    ) {
        for (PendingChunk<T> pending : inFlight.values()) {
            FutureTask<T> future = pending.future();
            if (!future.isDone()) {
                boolean cancelled = future.cancel(true);
                if (cancelled) {
                    outcomes.set(
                        pending.index(),
                        fallback.fallback(pending.chunk(), BUDGET_EXHAUSTED_CATEGORY, null)
                    );
                    continue;
                }
            }
            outcomes.set(pending.index(), completedOutcome(pending, fallback));
        }
    }

    private <T> T completedOutcome(PendingChunk<T> pending, ChunkFallback<T> fallback) {
        try {
            return pending.future().get();
        } catch (CancellationException ex) {
            return fallback.fallback(pending.chunk(), BUDGET_EXHAUSTED_CATEGORY, null);
        } catch (ExecutionException ex) {
            throw ex.getCause() instanceof RuntimeException cause ? cause : new CompletionException(ex.getCause());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new CompletionException(ex);
        }
    }

    private <T> void fillFallbacks(
        List<PullRequestDiffChunk> chunks,
        List<T> outcomes,
        int fromInclusive,
        int toExclusive,
        String category,
        ChunkFallback<T> fallback
    ) {
        for (int index = fromInclusive; index < toExclusive; index++) {
            if (outcomes.get(index) == null) {
                outcomes.set(index, fallback.fallback(chunks.get(index), category, null));
            }
        }
    }

    private static int requirePositive(int value, String name) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    @FunctionalInterface
    interface ChunkReviewer<T> {
        T review(PullRequestDiffChunk chunk);
    }

    @FunctionalInterface
    interface ChunkFallback<T> {
        T fallback(PullRequestDiffChunk chunk, String category, RuntimeException failure);
    }

    private record PendingChunk<T>(int index, PullRequestDiffChunk chunk, FutureTask<T> future) {
    }
}
