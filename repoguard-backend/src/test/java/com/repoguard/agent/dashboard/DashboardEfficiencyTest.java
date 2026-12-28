package com.repoguard.agent.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import com.repoguard.agent.mapper.DashboardMapper.ReviewUsage;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DashboardEfficiencyTest {
    @Test
    void deduplicatesPullRequestsAndPreservesUnpricedOrUnreportedSamples() {
        var rows = List.of(
            new ReviewUsage("2026-01-01", "a/r", 1, "model", 10, "reuseV1=1,2,0,1,120,0.002000", 2L, 0L, new BigDecimal("0.120")),
            new ReviewUsage("2026-01-02", "a/r", 1, "model", 20, "reuseV1=1,0,1,0,80,unknown", 1L, 1L, null),
            new ReviewUsage("2026-01-02", "b/r", 1, "other", 100, "malformed", null, null, null));
        var result = DashboardQualityFacade.efficiency(rows);
        var total = result.getFirst();
        assertThat(total.pullRequests()).isEqualTo(2);
        assertThat(total.calls()).isEqualTo(3);
        assertThat(total.uncertain()).isOne();
        assertThat(total.missing()).isOne();
        assertThat(total.accountedCost()).isEqualTo("0.120");
        assertThat(total.savedCost()).isNull();
        assertThat(total.reused()).isEqualTo(2);
        assertThat(total.savedTokens()).isEqualTo(200);
        assertThat(total.missed()).isEqualTo(2);
        assertThat(total.sameHead()).isOne();
        assertThat(total.bypassed()).isOne();
        assertThat(total.p50Seconds()).isEqualTo(20);
        assertThat(total.p95Seconds()).isEqualTo(100);
        assertThat(result.get(1).savedCost()).isEqualTo("0.002000");
        assertThat(result.get(2).accountedCost()).isNull();
        assertThat(result).extracting(row -> row.dimension())
            .containsExactly("total", "day", "day", "model", "model", "repository", "repository");
    }

    @Test
    void boundsSampleAndComputesNearestRankWithEvenPopulation() {
        var rows = IntStream.rangeClosed(1, 2001).mapToObj(i ->
            new ReviewUsage("2026-02-01", "a/r", i, "m", i, null, 1L, 0L, BigDecimal.ZERO)).toList();
        var total = DashboardQualityFacade.efficiency(rows).getFirst();
        assertThat(total.tasks()).isEqualTo(2000);
        assertThat(total.p50Seconds()).isEqualTo(1000);
        assertThat(total.p95Seconds()).isEqualTo(1900);
        assertThat(total.accountedCost()).isEqualTo("0");
        assertThat(total.savedCost()).isNull();
        assertThat(DashboardQualityFacade.efficiency(List.of())).isEmpty();
    }
}
