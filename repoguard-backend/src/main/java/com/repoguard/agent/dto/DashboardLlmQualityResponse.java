package com.repoguard.agent.dto;

import java.util.List;

public record DashboardLlmQualityResponse(
    List<LlmQualityByModelDto> byModel,
    List<LlmQualityByRepositoryDto> byRepository,
    List<LlmQualityTrendPointDto> trend,
    List<ReviewEfficiency> efficiency,
    Boolean efficiencyLimited
) {
    public DashboardLlmQualityResponse(List<LlmQualityByModelDto> byModel,
        List<LlmQualityByRepositoryDto> byRepository, List<LlmQualityTrendPointDto> trend) {
        this(byModel, byRepository, trend, List.of(), false);
    }

    public record ReviewEfficiency(String dimension, String label, long tasks, long pullRequests,
        long calls, long uncertain, long missing, String accountedCost, Integer p50Seconds, Integer p95Seconds,
        long reused, long missed, long sameHead, long bypassed, long savedTokens, String savedCost) {}
}
