package com.repoguard.agent.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * Starts a privacy-safe evaluation from a dataset directory outside the repository.
 * The request deliberately carries no source, patch, prompt or provider payload.
 */
public record LlmEvaluationRunRequest(
    @NotBlank @Size(max = 128) String runKey,
    @NotBlank @Size(max = 512) String dataDirectory,
    @NotNull @Min(1) @Max(8) Integer maxConcurrency,
    @NotNull @Min(1) @Max(1_000_000) Long maxTokens,
    @NotNull @DecimalMin("0.0") @DecimalMax("999999999999.99999999")
    @Digits(integer = 12, fraction = 8) BigDecimal maxCost,
    @NotNull @Min(1) @Max(3_600) Integer maxDurationSeconds,
    @Size(min = 1, max = 100) java.util.List<@NotBlank @Size(max = 128) String> sampleIds,
    Boolean compactPrompt, Boolean extendedChunkOutput
) {
    public LlmEvaluationRunRequest(String runKey, String dataDirectory, Integer maxConcurrency,
        Long maxTokens, BigDecimal maxCost, Integer maxDurationSeconds, java.util.List<String> sampleIds, Boolean compactPrompt) {
        this(runKey, dataDirectory, maxConcurrency, maxTokens, maxCost, maxDurationSeconds, sampleIds, compactPrompt, false);
    }

    public LlmEvaluationRunRequest(String runKey, String dataDirectory, Integer maxConcurrency,
        Long maxTokens, BigDecimal maxCost, Integer maxDurationSeconds) {
        this(runKey, dataDirectory, maxConcurrency, maxTokens, maxCost, maxDurationSeconds, null, null);
    }

    public LlmEvaluationRunRequest(String runKey, String dataDirectory, Integer maxConcurrency,
        Long maxTokens, BigDecimal maxCost, Integer maxDurationSeconds, java.util.List<String> sampleIds) {
        this(runKey, dataDirectory, maxConcurrency, maxTokens, maxCost, maxDurationSeconds, sampleIds, null);
    }
}
