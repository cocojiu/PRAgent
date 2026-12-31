package com.repoguard.agent.review;

import java.util.List;
import java.util.Locale;

public record PullRequestDiffTruncation(
    List<Reason> reasons,
    int pagesFetched,
    int filesReturned,
    long retainedBytes,
    Integer totalFiles,
    int incomplete,
    int sensitiveGaps
) {

    public PullRequestDiffTruncation(List<Reason> reasons, int pages, int files, long bytes) {
        this(reasons, pages, files, bytes, null, 0, 0);
    }

    public PullRequestDiffTruncation withTotal(Integer total) {
        return new PullRequestDiffTruncation(reasons, pagesFetched, filesReturned, retainedBytes,
            total != null && total >= filesReturned ? total : null, incomplete, sensitiveGaps);
    }

    public String coverageLabel() {
        if (pagesFetched == 0 && totalFiles == null) return "GitHub diff fetched";
        int usable = filesReturned - incomplete;
        boolean known = totalFiles != null && totalFiles > 0;
        String ratio = known ? String.format(Locale.ROOT, "%.1f%%", 100.0 * usable / totalFiles) : "未知";
        String gaps = known ? String.valueOf(totalFiles - usable) : "至少 " + incomplete;
        return "补丁覆盖 " + ratio + " · 变更文件 " + (totalFiles == null ? "未知" : totalFiles)
            + " · 获取 " + filesReturned + " · 可用 " + usable + " · 缺失或不完整 " + gaps
            + " · 已知敏感缺口 " + sensitiveGaps
            + (truncated() || !known || usable < totalFiles ? "，请人工复核" : "");
    }

    public PullRequestDiffTruncation {
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
        pagesFetched = Math.max(0, pagesFetched);
        filesReturned = Math.max(0, filesReturned);
        retainedBytes = Math.max(0L, retainedBytes);
    }

    public static PullRequestDiffTruncation none() {
        return new PullRequestDiffTruncation(List.of(), 0, 0, 0L);
    }

    public boolean truncated() {
        return !reasons.isEmpty();
    }

    public String summary() {
        String reasonCodes = reasons.stream()
            .map(Reason::code)
            .distinct()
            .reduce((left, right) -> left + "," + right)
            .orElse("none");
        return "Pull request diff truncated: reasons=" + reasonCodes
            + ", pages=" + pagesFetched
            + ", files=" + filesReturned
            + ", retainedBytes=" + retainedBytes;
    }

    public enum Reason {
        MAX_PAGES,
        MAX_FILES,
        MAX_TOTAL_BYTES,
        MAX_PATCH_BYTES,
        TOTAL_TIMEOUT;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
