package com.repoguard.agent.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.repoguard.agent.config.GithubDiffBudgetProperties;
import com.repoguard.agent.review.PullRequestChangedFile;
import com.repoguard.agent.review.PullRequestDiffTruncation;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class GithubChangedFileBudgetAccumulatorTest {

    @Test
    void reportsMissingPartialAndUnfetchedFilesWithoutAssumingAnUnknownTotal() {
        var accumulator = new GithubChangedFileBudgetAccumulator(properties());
        accumulator.acceptPage(List.of(
            new PullRequestChangedFile("a.sql", "modified", 1, 0, null),
            new PullRequestChangedFile("b", "modified", 2, 0, "+one"),
            new PullRequestChangedFile("c", "modified", 1, 1, "@@ hunk\n+one\n-two")
        ), false);
        var stats = accumulator.finish(new GithubPaginator.PageTraversal(1, false, false)).truncation();
        assertThat(stats.withTotal(4).coverageLabel()).contains("25.0%", "可用 1", "缺失或不完整 3", "敏感缺口 1", "人工复核");
        assertThat(stats.withTotal(2).coverageLabel()).contains("未知", "至少 2").doesNotContain("%");
    }

    @Test
    void truncatesOnePatchOnUtf8BoundaryAndReportsReason() {
        GithubDiffBudgetProperties properties = properties();
        properties.setMaxPatchBytes(5);
        GithubChangedFileBudgetAccumulator accumulator = new GithubChangedFileBudgetAccumulator(properties);

        boolean wantsMore = accumulator.acceptPage(
            List.of(new PullRequestChangedFile("a.java", "modified", 1, 0, "ab中cd")),
            false
        );
        GithubChangedFileFetch result = accumulator.finish(new GithubPaginator.PageTraversal(1, false, false));

        assertThat(wantsMore).isTrue();
        assertThat(result.truncation().incomplete()).isOne();
        assertThat(result.files().getFirst().patch()).isEqualTo("ab中");
        assertThat(result.files().getFirst().patch().getBytes(StandardCharsets.UTF_8)).hasSize(5);
        assertThat(result.truncation().reasons())
            .containsExactly(PullRequestDiffTruncation.Reason.MAX_PATCH_BYTES);
    }

    @Test
    void stopsInsideCurrentPageBeforeFileAndByteBudgetsCanGrowUnbounded() {
        GithubDiffBudgetProperties fileProperties = properties();
        fileProperties.setMaxFiles(1);
        GithubChangedFileBudgetAccumulator fileAccumulator =
            new GithubChangedFileBudgetAccumulator(fileProperties);

        assertThat(fileAccumulator.acceptPage(List.of(file("a"), file("b")), true)).isFalse();
        GithubChangedFileFetch fileResult =
            fileAccumulator.finish(new GithubPaginator.PageTraversal(1, false, true));
        assertThat(fileResult.files()).hasSize(1);
        assertThat(fileResult.truncation().reasons())
            .containsExactly(PullRequestDiffTruncation.Reason.MAX_FILES);

        GithubDiffBudgetProperties byteProperties = properties();
        byteProperties.setMaxTotalBytes(55);
        GithubChangedFileBudgetAccumulator byteAccumulator =
            new GithubChangedFileBudgetAccumulator(byteProperties);
        assertThat(byteAccumulator.acceptPage(List.of(file("a"), file("b")), true)).isFalse();
        GithubChangedFileFetch byteResult =
            byteAccumulator.finish(new GithubPaginator.PageTraversal(1, false, true));
        assertThat(byteResult.files()).hasSizeLessThanOrEqualTo(1);
        assertThat(byteResult.truncation().reasons())
            .containsExactly(PullRequestDiffTruncation.Reason.MAX_TOTAL_BYTES);
    }

    @Test
    void reportsPageLimitAsExplicitDegradationReason() {
        GithubChangedFileBudgetAccumulator accumulator =
            new GithubChangedFileBudgetAccumulator(properties());
        accumulator.acceptPage(List.of(file("a")), true);

        GithubChangedFileFetch result =
            accumulator.finish(new GithubPaginator.PageTraversal(1, true, false));

        assertThat(result.truncation().truncated()).isTrue();
        assertThat(result.truncation().summary())
            .contains("reasons=max_pages")
            .contains("pages=1")
            .contains("files=1");
    }

    @Test
    void stopsAtElapsedBudgetBeforeRetainingAResponseThatArrivedTooLate() {
        GithubDiffBudgetProperties properties = properties();
        properties.setTotalTimeoutMs(1);
        AtomicLong now = new AtomicLong(10L);
        GithubChangedFileBudgetAccumulator accumulator =
            new GithubChangedFileBudgetAccumulator(properties, now::get);
        now.set(1_000_010L);

        assertThat(accumulator.acceptPage(List.of(file("late")), false)).isFalse();
        GithubChangedFileFetch result =
            accumulator.finish(new GithubPaginator.PageTraversal(1, false, true));

        assertThat(result.files()).isEmpty();
        assertThat(result.truncation().reasons())
            .containsExactly(PullRequestDiffTruncation.Reason.TOTAL_TIMEOUT);
    }

    private GithubDiffBudgetProperties properties() {
        GithubDiffBudgetProperties properties = new GithubDiffBudgetProperties();
        properties.setMaxPages(10);
        properties.setMaxFiles(100);
        properties.setMaxTotalBytes(1_000_000);
        properties.setMaxPatchBytes(1_000);
        properties.setTotalTimeoutMs(90_000);
        return properties;
    }

    private PullRequestChangedFile file(String name) {
        return new PullRequestChangedFile(name, "modified", 1, 0, "p");
    }
}
