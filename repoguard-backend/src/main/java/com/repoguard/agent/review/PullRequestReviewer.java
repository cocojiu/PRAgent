package com.repoguard.agent.review;

import com.repoguard.agent.entity.ReviewTask;

public interface PullRequestReviewer {

    ReviewResult review(ReviewTask task, PullRequestDiff diff);

    /** Bound only while the worker reviews a claimed attempt. Capture before scheduling chunks. */
    final class PendingReuse {
        private static final ScopedValue<PendingReuse> CURRENT = ScopedValue.newInstance();
        private final java.util.List<Runnable> writes = new java.util.ArrayList<>();
        private boolean closed;

        static PendingReuse current() { return CURRENT.isBound() ? CURRENT.get() : null; }

        public <T> T collect(java.util.function.Supplier<T> action) {
            try {
                return ScopedValue.where(CURRENT, this).call(action::get);
            } finally {
                synchronized (this) { closed = true; }
            }
        }

        synchronized void stage(Runnable write) {
            if (!closed) writes.add(write);
        }

        public synchronized void persisted(ReviewResult result) {
            if (!closed) return;
            if (!LlmStatus.COMPLETED.code().equals(result.llmStatus()) || !LlmParseStatus.PARSED.is(result.llmParseStatus())
                || Thread.currentThread().isInterrupted()) {
                writes.clear();
                return;
            }
            for (var write : writes) {
                try { write.run(); }
                catch (RuntimeException ignored) {
                    org.slf4j.LoggerFactory.getLogger(PendingReuse.class).warn("Skipped incremental cache write");
                }
            }
            writes.clear();
        }
    }

    default ReviewResult review(ReviewTask task, PullRequestDiff diff, ReviewDeadline deadline) {
        deadline.requireRemaining("review");
        return review(task, diff);
    }
}
