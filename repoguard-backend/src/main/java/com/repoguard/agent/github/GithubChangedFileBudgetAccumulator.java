package com.repoguard.agent.github;

import com.repoguard.agent.config.GithubDiffBudgetProperties;
import com.repoguard.agent.review.DiffRiskClassifier;
import com.repoguard.agent.review.PullRequestChangedFile;
import com.repoguard.agent.review.PullRequestDiffTruncation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

final class GithubChangedFileBudgetAccumulator {

    private static final int ESTIMATED_JSON_OVERHEAD_BYTES = 48;

    private final GithubDiffBudgetProperties properties;
    private final LongSupplier nanoTime;
    private final long deadlineNanos;
    private final List<PullRequestChangedFile> files = new ArrayList<>();
    private final EnumSet<PullRequestDiffTruncation.Reason> reasons =
        EnumSet.noneOf(PullRequestDiffTruncation.Reason.class);
    private long retainedBytes;
    private int incomplete;
    private int sensitiveGaps;
    private final DiffRiskClassifier risk = new DiffRiskClassifier();

    GithubChangedFileBudgetAccumulator(GithubDiffBudgetProperties properties) {
        this(properties, System::nanoTime);
    }

    GithubChangedFileBudgetAccumulator(
        GithubDiffBudgetProperties properties,
        LongSupplier nanoTime
    ) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        long timeoutNanos = this.properties.getTotalTimeoutMs() * 1_000_000L;
        long now = nanoTime.getAsLong();
        this.deadlineNanos = Long.MAX_VALUE - now < timeoutNanos ? Long.MAX_VALUE : now + timeoutNanos;
    }

    private boolean incompletePatch(PullRequestChangedFile file, PullRequestChangedFile retained) {
        String patch = retained.patch();
        if (patch == null || patch.isBlank() || !patch.equals(file.patch())) return true;
        if (file.additions() == null || file.deletions() == null) return false;
        int added = 0;
        int deleted = 0;
        for (int i = 0; i < patch.length(); i++) {
            if (i != 0 && patch.charAt(i - 1) != '\n') continue;
            if (patch.charAt(i) == '+') added++;
            if (patch.charAt(i) == '-') deleted++;
        }
        return added != file.additions() || deleted != file.deletions();
    }

    boolean acceptPage(List<PullRequestChangedFile> pageItems, boolean sourceHasMore) {
        if (deadlineExceeded()) {
            reasons.add(PullRequestDiffTruncation.Reason.TOTAL_TIMEOUT);
            return false;
        }
        for (PullRequestChangedFile file : pageItems) {
            if (deadlineExceeded()) {
                reasons.add(PullRequestDiffTruncation.Reason.TOTAL_TIMEOUT);
                return false;
            }
            if (files.size() >= properties.getMaxFiles()) {
                reasons.add(PullRequestDiffTruncation.Reason.MAX_FILES);
                return false;
            }
            PullRequestChangedFile retained = retainWithinPatchBudget(file);
            long fileBytes = retainedBytes(retained);
            if (fileBytes > properties.getMaxTotalBytes() - retainedBytes) {
                reasons.add(PullRequestDiffTruncation.Reason.MAX_TOTAL_BYTES);
                return false;
            }
            if (incompletePatch(file, retained)) {
                incomplete++;
                if (risk.priority(retained) < 4) sensitiveGaps++;
            }
            files.add(retained);
            retainedBytes += fileBytes;
        }
        if (sourceHasMore && files.size() >= properties.getMaxFiles()) {
            reasons.add(PullRequestDiffTruncation.Reason.MAX_FILES);
            return false;
        }
        if (sourceHasMore && retainedBytes >= properties.getMaxTotalBytes()) {
            reasons.add(PullRequestDiffTruncation.Reason.MAX_TOTAL_BYTES);
            return false;
        }
        if (deadlineExceeded()) {
            reasons.add(PullRequestDiffTruncation.Reason.TOTAL_TIMEOUT);
            return false;
        }
        return true;
    }

    private boolean deadlineExceeded() {
        return nanoTime.getAsLong() >= deadlineNanos;
    }

    GithubChangedFileFetch finish(GithubPaginator.PageTraversal traversal) {
        if (traversal.pageLimitReached()) {
            reasons.add(PullRequestDiffTruncation.Reason.MAX_PAGES);
        }
        return new GithubChangedFileFetch(
            files,
            new PullRequestDiffTruncation(
                List.copyOf(reasons),
                traversal.pagesFetched(),
                files.size(),
                retainedBytes, null, incomplete, sensitiveGaps
            )
        );
    }

    private PullRequestChangedFile retainWithinPatchBudget(PullRequestChangedFile file) {
        String patch = file == null ? null : file.patch();
        String retainedPatch = truncateUtf8(patch, properties.getMaxPatchBytes());
        if (patch != null && !patch.equals(retainedPatch)) {
            reasons.add(PullRequestDiffTruncation.Reason.MAX_PATCH_BYTES);
        }
        if (file == null) {
            return new PullRequestChangedFile(null, null, null, null, retainedPatch);
        }
        return new PullRequestChangedFile(
            file.filename(),
            file.status(),
            file.additions(),
            file.deletions(),
            retainedPatch
        );
    }

    private long retainedBytes(PullRequestChangedFile file) {
        return ESTIMATED_JSON_OVERHEAD_BYTES
            + utf8Length(file.filename())
            + utf8Length(file.status())
            + utf8Length(file.patch());
    }

    private int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private String truncateUtf8(String value, int maxBytes) {
        if (value == null || utf8Length(value) <= maxBytes) {
            return value;
        }
        int bytes = 0;
        int end = 0;
        while (end < value.length()) {
            int codePoint = value.codePointAt(end);
            int codePointBytes = utf8Bytes(codePoint);
            if (bytes + codePointBytes > maxBytes) {
                break;
            }
            bytes += codePointBytes;
            end += Character.charCount(codePoint);
        }
        return value.substring(0, end);
    }

    private int utf8Bytes(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }
}
