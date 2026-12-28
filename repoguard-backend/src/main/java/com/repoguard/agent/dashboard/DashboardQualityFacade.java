package com.repoguard.agent.dashboard;

import com.repoguard.agent.config.CacheNames;
import com.repoguard.agent.dto.DashboardLlmQualityModelStat;
import com.repoguard.agent.dto.DashboardLlmQualityRepositoryStat;
import com.repoguard.agent.dto.DashboardLlmQualityResponse;
import com.repoguard.agent.dto.DashboardLlmQualityTrendCount;
import com.repoguard.agent.review.quality.LlmQualityComparisonProvider;
import com.repoguard.agent.dto.DashboardLlmQualityResponse.ReviewEfficiency;
import com.repoguard.agent.mapper.DashboardMapper.ReviewUsage;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public class DashboardQualityFacade implements LlmQualityComparisonProvider {

    private final DashboardLlmQualityStatsAssembler llmQualityStatsAssembler;
    private final DashboardLlmQualityTrendBuilder llmQualityTrendBuilder;
    private final DashboardReviewTrendWindow reviewTrendWindow;
    private final DashboardSnapshotStore snapshotStore;
    private final DashboardDailySnapshotService dailySnapshotService;

    public DashboardQualityFacade(
        DashboardLlmQualityStatsAssembler llmQualityStatsAssembler,
        DashboardLlmQualityTrendBuilder llmQualityTrendBuilder,
        DashboardReviewTrendWindow reviewTrendWindow,
        DashboardSnapshotStore snapshotStore,
        DashboardDailySnapshotService dailySnapshotService
    ) {
        this.llmQualityStatsAssembler =
            Objects.requireNonNull(llmQualityStatsAssembler, "llmQualityStatsAssembler must not be null");
        this.llmQualityTrendBuilder =
            Objects.requireNonNull(llmQualityTrendBuilder, "llmQualityTrendBuilder must not be null");
        this.reviewTrendWindow = Objects.requireNonNull(reviewTrendWindow, "reviewTrendWindow must not be null");
        this.snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore must not be null");
        this.dailySnapshotService =
            Objects.requireNonNull(dailySnapshotService, "dailySnapshotService must not be null");
    }

    public DashboardLlmQualityResponse getLlmQuality(Integer llmTrendDays) {
        return snapshotStore.getOrLoad(
            CacheNames.DASHBOARD_LLM_QUALITY + ":" + DashboardLlmTrendDays.normalize(llmTrendDays),
            () -> buildLlmQuality(llmTrendDays)
        );
    }

    private DashboardLlmQualityResponse buildLlmQuality(Integer llmTrendDays) {
        LocalDate latestReviewDate = dailySnapshotService.latestReviewDate();
        LocalDate reviewTrendStartDate = reviewTrendWindow.startDate(latestReviewDate);
        DashboardLlmQualityTrendBuilder.Window llmTrendWindow =
            llmQualityTrendBuilder.window(llmTrendDays, latestReviewDate);
        List<DashboardLlmQualityModelStat> modelStats =
            dailySnapshotService.selectLlmQualityByModelStats(reviewTrendStartDate);
        List<DashboardLlmQualityRepositoryStat> repositoryStats =
            dailySnapshotService.selectLlmQualityByRepositoryStats(reviewTrendStartDate);
        List<DashboardLlmQualityTrendCount> trendCounts =
            dailySnapshotService.selectLlmQualityTrendCounts(llmTrendWindow.startDate());
        var rows = dailySnapshotService.usage(llmTrendWindow);
        return new DashboardLlmQualityResponse(
            llmQualityStatsAssembler.assembleByModel(modelStats),
            llmQualityStatsAssembler.assembleByRepository(repositoryStats),
            llmQualityTrendBuilder.build(trendCounts, llmTrendWindow), efficiency(rows), rows.size() > 2000
        );
    }

    static List<ReviewEfficiency> efficiency(List<ReviewUsage> rows) {
        if (rows.isEmpty()) return List.of();
        var sample = rows.stream().limit(2000).toList();
        var results = new java.util.ArrayList<ReviewEfficiency>();
        results.add(summarize("total", "all", sample));
        append(results, "day", sample, ReviewUsage::dayKey, 90);
        append(results, "model", sample, ReviewUsage::model, 10);
        append(results, "repository", sample, ReviewUsage::repository, 10);
        return List.copyOf(results);
    }

    private static void append(List<ReviewEfficiency> out, String dimension, List<ReviewUsage> sample,
        java.util.function.Function<ReviewUsage, String> group, int limit) {
        var grouped = sample.stream().collect(java.util.stream.Collectors.groupingBy(group));
        var order = java.util.Comparator.comparing(ReviewEfficiency::label);
        grouped.entrySet().stream().map(e -> summarize(dimension, e.getKey(), e.getValue()))
            .sorted("day".equals(dimension) ? order : java.util.Comparator.comparingLong(ReviewEfficiency::tasks)
                .reversed().thenComparing(order)).limit(limit).forEach(out::add);
    }

    private static final java.util.regex.Pattern REUSE = java.util.regex.Pattern.compile(
        "reuseV1=([0-9]{1,6}),([0-9]{1,6}),([0-9]{1,6}),([0-9]{1,6}),([0-9]{1,15}),(unknown|[0-9]{1,20}[.][0-9]{1,8})");

    private static ReviewEfficiency summarize(String dimension, String label, List<ReviewUsage> rows) {
        long calls = 0, uncertain = 0, missing = 0, hits = 0, misses = 0, same = 0, bypass = 0, tokens = 0;
        BigDecimal cost = null, saved = BigDecimal.ZERO;
        var durations = new java.util.ArrayList<Integer>();
        record Pr(String repository, int number) {}
        var prs = new java.util.HashSet<Pr>();
        for (var row : rows) {
            if (row.seconds() != null && row.seconds() >= 0) durations.add(row.seconds());
            prs.add(new Pr(row.repository(), row.prNumber()));
            if (row.calls() == null) missing++;
            else calls += row.calls();
            if (row.uncertain() != null) uncertain += row.uncertain();
            if (row.cost() != null) cost = cost == null ? row.cost() : cost.add(row.cost());
            var match = REUSE.matcher(Objects.toString(row.reuse(), ""));
            if (!match.matches()) continue;
            hits += Long.parseLong(match.group(1));
            misses += Long.parseLong(match.group(2));
            same += Long.parseLong(match.group(3));
            bypass += Long.parseLong(match.group(4));
            tokens += Long.parseLong(match.group(5));
            if (saved != null) saved = "unknown".equals(match.group(6)) ? null : saved.add(new BigDecimal(match.group(6)));
        }
        durations.sort(Integer::compare);
        int n = durations.size();
        return new ReviewEfficiency(dimension, label, rows.size(), prs.size(), calls, uncertain, missing,
            cost == null ? null : cost.toPlainString(), n == 0 ? null : durations.get((n - 1) / 2),
            n == 0 ? null : durations.get((95 * n - 1) / 100), hits, misses, same, bypass, tokens,
            hits == 0 || saved == null ? null : saved.toPlainString());
    }
}
