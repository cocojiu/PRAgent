package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.review.ReviewPolicyProvider;
import com.repoguard.agent.review.ReviewPolicySettings;
import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.external.ExternalCallException;
import com.repoguard.agent.external.ExternalCallResilience;
import com.repoguard.agent.external.ExternalHttpJsonResponseReader;
import com.repoguard.agent.external.ExternalHttpResponseReader;
import com.repoguard.agent.observability.RepoGuardMetrics;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import com.repoguard.agent.dto.LlmEvaluationRunDto.Truncation;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class LlmPullRequestReviewerTest {

    @Test
    void constructorRejectsMissingPromptBuilder() {
        assertThatThrownBy(() -> new LlmPullRequestReviewer(
            org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            RestClient.builder(),
            org.mockito.Mockito.mock(RepoGuardMetrics.class),
            org.mockito.Mockito.mock(ExternalCallResilience.class),
            null,
            org.mockito.Mockito.mock(LlmReviewPipeline.class),
            responseReader(),
            responseExtractor()
        ))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("promptBuilder");
    }

    @Test
    void constructorRejectsMissingMetrics() {
        assertThatThrownBy(() -> new LlmPullRequestReviewer(
            org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            RestClient.builder(),
            null,
            org.mockito.Mockito.mock(ExternalCallResilience.class),
            new LlmReviewPromptBuilder(),
            org.mockito.Mockito.mock(LlmReviewPipeline.class),
            responseReader(),
            responseExtractor()
        ))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("metrics");
    }

    @Test
    void constructorRejectsMissingResilience() {
        assertThatThrownBy(() -> new LlmPullRequestReviewer(
            org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            RestClient.builder(),
            org.mockito.Mockito.mock(RepoGuardMetrics.class),
            null,
            new LlmReviewPromptBuilder(),
            org.mockito.Mockito.mock(LlmReviewPipeline.class),
            responseReader(),
            responseExtractor()
        ))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("resilience");
    }

    @Test
    void constructorRejectsMissingResponseReader() {
        assertThatThrownBy(() -> new LlmPullRequestReviewer(
            org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            RestClient.builder(),
            org.mockito.Mockito.mock(RepoGuardMetrics.class),
            org.mockito.Mockito.mock(ExternalCallResilience.class),
            new LlmReviewPromptBuilder(),
            org.mockito.Mockito.mock(LlmReviewPipeline.class),
            null,
            responseExtractor()
        ))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("responseReader");
    }

    @Test
    void constructorRejectsMissingReviewPipeline() {
        assertThatThrownBy(() -> new LlmPullRequestReviewer(
            org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            RestClient.builder(),
            org.mockito.Mockito.mock(RepoGuardMetrics.class),
            org.mockito.Mockito.mock(ExternalCallResilience.class),
            new LlmReviewPromptBuilder(),
            null,
            responseReader(),
            responseExtractor()
        ))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("reviewPipeline");
    }

    @Test
    void constructorRejectsMissingResponseExtractor() {
        assertThatThrownBy(() -> new LlmPullRequestReviewer(
            org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            RestClient.builder(),
            org.mockito.Mockito.mock(RepoGuardMetrics.class),
            org.mockito.Mockito.mock(ExternalCallResilience.class),
            new LlmReviewPromptBuilder(),
            org.mockito.Mockito.mock(LlmReviewPipeline.class),
            responseReader(),
            null
        ))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("responseExtractor");
    }

    @Test
    void evaluationUsesCandidateModelOnlyWhenConfiguredProviderIsReady() {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        when(reviewPolicyProvider.getSettings()).thenReturn(llmSettings());
        when(ruleBasedReviewer.review(any(PullRequestDiff.class))).thenReturn(ReviewResult.completed("INFO", List.of()));
        when(ruleBasedReviewer.review(any(PullRequestDiff.class), any(ReviewDeadline.class)))
            .thenReturn(ReviewResult.completed("INFO", List.of()));
        TestableLlmPullRequestReviewer reviewer = new TestableLlmPullRequestReviewer(
            reviewPolicyProvider, ruleBasedReviewer, new ArrayList<>()
        );

        ReviewResult result = reviewer.reviewForEvaluation(
            new ReviewTask(), new PullRequestDiff("org", "repo", 1, List.of()),
            ReviewDeadline.unlimited(), " OPENAI ", "gpt-candidate"
        );

        assertThat(result.llmStatus()).isEqualTo("COMPLETED");
        assertThat(result.llmParseStatus()).isEqualTo("parsed");
        assertThatThrownBy(() -> reviewer.reviewForEvaluation(
            new ReviewTask(), new PullRequestDiff("org", "repo", 1, List.of()),
            ReviewDeadline.unlimited(), "azure", "gpt-candidate"
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void evaluationRejectsDisabledOrIncompleteLlmConfiguration() {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        when(reviewPolicyProvider.getSettings()).thenReturn(ReviewPolicySettings.empty());
        TestableLlmPullRequestReviewer reviewer = new TestableLlmPullRequestReviewer(
            reviewPolicyProvider, ruleBasedReviewer, new ArrayList<>()
        );

        assertThatThrownBy(() -> reviewer.reviewForEvaluation(
            new ReviewTask(), new PullRequestDiff("org", "repo", 1, List.of()),
            ReviewDeadline.unlimited(), "openai", "gpt-candidate"
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reviewFallsBackToRulesWhenLlmCircuitIsOpen() {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        RepoGuardMetrics metrics = org.mockito.Mockito.mock(RepoGuardMetrics.class);
        ExternalCallResilience resilience = org.mockito.Mockito.mock(ExternalCallResilience.class);
        ReviewPolicySettings settings = llmSettings();
        PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of());

        when(reviewPolicyProvider.getSettings()).thenReturn(settings);
        when(resilience.llm(eq("chat_completions"), any(), any(), any(), any())).thenThrow(new ExternalCallException(
            "LLM",
            "llm_circuit_open",
            false,
            null,
            "operation=chat_completions",
            null
        ));
        when(ruleBasedReviewer.review(diff)).thenReturn(ReviewResult.completed("LOW", List.of()));

        ReviewResult result = reviewer(
            reviewPolicyProvider,
            ruleBasedReviewer,
            metrics,
            resilience
        ).review(new ReviewTask(), diff);

        assertThat(result.llmStatus()).isEqualTo("FALLBACK");
        assertThat(result.statusDetail()).contains("llm_circuit_open");
        assertThat(result.riskLevel()).isEqualTo("INFO");
        assertThat(result.llmProvider()).isEqualTo("openai");
        assertThat(result.llmModel()).isEqualTo("gpt-test");
        assertThat(result.llmDurationMs()).isNotNull();
        assertThat(result.llmParseStatus()).isEqualTo("fallback");
        assertThat(result.llmPromptSummary()).contains("files=0");
        verify(metrics).llmFallback("llm_circuit_open");
    }

    @Test
    void reviewSplitsLargeDiffAndAggregatesFindings() {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        ReviewPolicySettings settings = llmSettings();
        List<PullRequestDiff> reviewedChunks = new ArrayList<>();
        PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of(
            file("src/main/resources/db/migration/V22__risk.sql", 180, 20),
            file("src/main/java/com/repoguard/agent/security/AuthTokenFilter.java", 140, 30),
            file("src/main/resources/application-prod.yml", 20, 5),
            file(".github/workflows/deploy.yml", 35, 6),
            file("package.json", 12, 3),
            file("src/main/java/com/repoguard/agent/service/A.java", 110, 30),
            file("src/main/java/com/repoguard/agent/service/B.java", 120, 30)
        ));

        when(reviewPolicyProvider.getSettings()).thenReturn(settings);
        when(ruleBasedReviewer.review(diff)).thenReturn(ReviewResult.completed("INFO", List.of()));

        ReviewResult result = new TestableLlmPullRequestReviewer(
            reviewPolicyProvider,
            ruleBasedReviewer,
            reviewedChunks
        ).review(new ReviewTask(), diff);

        assertThat(reviewedChunks).hasSizeGreaterThan(1);
        assertThat(reviewedChunks)
            .allSatisfy(chunk -> assertThat(chunk.files()).hasSizeLessThanOrEqualTo(4));
        assertThat(result.riskLevel()).isEqualTo("INFO");
        assertThat(result.findings()).hasSize(reviewedChunks.size());
        assertThat(result.llmParseStatus()).isEqualTo("parsed");
        assertThat(result.llmPromptSummary()).contains("chunked=true", "aggregateRisk=INFO");
        assertThat(result.llmPromptSummary()).contains("rulesApplied=true", "ruleFindings=0");
        assertThat(result.llmPromptTokens()).isEqualTo(reviewedChunks.size() * 100);
        assertThat(result.llmCompletionTokens()).isEqualTo(reviewedChunks.size() * 20);
        assertThat(result.llmTotalTokens()).isEqualTo(reviewedChunks.size() * 120);
        assertThat(result.llmEstimatedCost()).isEqualByComparingTo(BigDecimal.valueOf(reviewedChunks.size() * 80).movePointLeft(6));
    }

    @Test
    void reviewCombinesLlmAndRuleFindingsWhenLlmSucceeds() {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        ReviewPolicySettings settings = llmSettings(99, 700, 4, 450);
        List<PullRequestDiff> reviewedChunks = new ArrayList<>();
        PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of(
            file("src/main/java/com/repoguard/agent/service/A.java", 10, 2)
        ));

        when(reviewPolicyProvider.getSettings()).thenReturn(settings);
        when(ruleBasedReviewer.review(diff)).thenReturn(ReviewResult.completed(
            "HIGH",
            List.of(new ReviewFindingResult(
                "HIGH",
                "RULE",
                "RG-JAVA-002",
                "src/main/java/com/repoguard/agent/service/A.java",
                12,
                "Rule finding",
                "Use logger"
            ))
        ));

        ReviewResult result = new TestableLlmPullRequestReviewer(
            reviewPolicyProvider,
            ruleBasedReviewer,
            reviewedChunks
        ).review(new ReviewTask(), diff);

        assertThat(result.llmStatus()).isEqualTo("COMPLETED");
        assertThat(result.riskLevel()).isEqualTo("MEDIUM");
        assertThat(result.findings()).extracting(ReviewFindingResult::source).containsExactly("LLM", "RULE");
        assertThat(result.llmPromptSummary()).contains("rulesApplied=true", "ruleFindings=1", "mergedFindings=2");
    }

    @Test
    void reviewParsesOctetStreamLlmResponseAsUtf8Json() throws Exception {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] response = """
                {
                  "choices": [
                    {
                      "message": {
                        "content": "{\\"riskLevel\\":\\"LOW\\",\\"findings\\":[]}"
                      }
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 321,
                    "completion_tokens": 45,
                    "total_tokens": 366
                  }
                }
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReviewPolicySettings settings = llmSettings(
                99,
                700,
                4,
                450,
                "http://127.0.0.1:" + server.getAddress().getPort()
            );
            PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of(
                file("src/main/java/com/repoguard/agent/service/A.java", 10, 2)
            ));

            when(reviewPolicyProvider.getSettings()).thenReturn(settings);
            when(ruleBasedReviewer.review(diff)).thenReturn(ReviewResult.completed("INFO", List.of()));

            ReviewResult result = reviewer(
                reviewPolicyProvider,
                ruleBasedReviewer,
                null,
                null
            ).review(new ReviewTask(), diff);

            assertThat(result.llmStatus()).isEqualTo("COMPLETED");
            assertThat(result.llmParseStatus()).isEqualTo("parsed");
            assertThat(result.llmPromptTokens()).isEqualTo(321);
            assertThat(result.llmCompletionTokens()).isEqualTo(45);
            assertThat(result.llmTotalTokens()).isEqualTo(366);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void openAiProviderReceivesStrictReviewJsonSchema() throws Exception {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        AtomicReference<Map<String, Object>> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestBody.set(readRequestBody(exchange.getRequestBody()));
            byte[] response = """
                {"choices":[{"message":{"content":"{\\"riskLevel\\":\\"INFO\\",\\"findings\\":[]}"}}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReviewPolicySettings settings = llmSettings(99, 700, 4, 450,
                "http://127.0.0.1:" + server.getAddress().getPort());
            when(reviewPolicyProvider.getSettings()).thenReturn(settings);
            when(ruleBasedReviewer.review(any(PullRequestDiff.class))).thenReturn(ReviewResult.completed("INFO", List.of()));

            reviewer(reviewPolicyProvider, ruleBasedReviewer, null, null).review(
                new ReviewTask(),
                new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of())
            );

            Map<String, Object> format = (Map<String, Object>) requestBody.get().get("response_format");
            assertThat(format).containsEntry("type", "json_schema");
            assertThat((Map<String, Object>) format.get("json_schema"))
                .containsEntry("name", LlmStructuredOutputSchemas.REVIEW_SCHEMA_NAME)
                .containsEntry("strict", true);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void unsupportedStructuredOutputRetriesOnceWithLegacyParserPayload() throws Exception {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<Map<String, Object>> secondRequest = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            int request = requests.incrementAndGet();
            Map<String, Object> body = readRequestBody(exchange.getRequestBody());
            if (request == 2) {
                secondRequest.set(body);
            }
            byte[] response = request == 1
                ? "{\"error\":\"response_format json_schema is unsupported\"}".getBytes(StandardCharsets.UTF_8)
                : "{\"choices\":[{\"message\":{\"content\":\"{\\\"riskLevel\\\":\\\"INFO\\\",\\\"findings\\\":[]}\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(request == 1 ? 400 : 200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReviewPolicySettings settings = llmSettings(99, 700, 4, 450,
                "http://127.0.0.1:" + server.getAddress().getPort());
            when(reviewPolicyProvider.getSettings()).thenReturn(settings);
            when(ruleBasedReviewer.review(any(PullRequestDiff.class))).thenReturn(ReviewResult.completed("INFO", List.of()));

            ReviewResult result = reviewer(reviewPolicyProvider, ruleBasedReviewer, null, null).review(
                new ReviewTask(),
                new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of())
            );

            assertThat(requests).hasValue(2);
            assertThat(secondRequest.get()).doesNotContainKey("response_format");
            assertThat(result.llmStatus()).isEqualTo("COMPLETED");
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void evaluationAndPreflightBudgetsBlockStructuredOutputFallbackBeforeSecondHttpRequest(boolean preflight) throws Exception {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.incrementAndGet();
            byte[] response = "{\"error\":\"response_format json_schema is unsupported\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReviewPolicySettings settings = llmSettings(
                99,
                700,
                4,
                450,
                "http://127.0.0.1:" + server.getAddress().getPort()
            );
            ReviewTask task = new ReviewTask();
            PullRequestDiff diff = new PullRequestDiff(
                "repo-guard-demo",
                "spring-boot-demo",
                512,
                List.of()
            );
            LlmReviewPromptBuilder promptBuilder = new LlmReviewPromptBuilder();
            LlmReviewContext context = promptBuilder.buildContext(diff);
            LlmEvaluationBudget probe = new LlmEvaluationBudget(100_000, BigDecimal.TEN);
            probe.reserve(
                promptBuilder.systemPrompt(),
                promptBuilder.buildPrompt(task, diff, context),
                settings.maxTokens(),
                settings.inputTokenPricePerMillion(),
                settings.outputTokenPricePerMillion()
            );
            LlmEvaluationBudget budget = new LlmEvaluationBudget(probe.accountedTokens(), BigDecimal.TEN);
            when(reviewPolicyProvider.getSettings()).thenReturn(settings);
            when(ruleBasedReviewer.review(any(PullRequestDiff.class))).thenReturn(
                ReviewResult.completed("INFO", List.of())
            );
            when(ruleBasedReviewer.review(any(PullRequestDiff.class), any(ReviewDeadline.class))).thenReturn(
                ReviewResult.completed("INFO", List.of())
            );

            var runner = reviewer(reviewPolicyProvider, ruleBasedReviewer, null, null);
            assertThatThrownBy(() -> {
                if (preflight) runner.reviewForPreflight(task, diff, ReviewDeadline.unlimited(), settings, budget);
                else runner.reviewForEvaluation(task, diff, ReviewDeadline.unlimited(), "openai", "gpt-test", budget);
            }).isInstanceOf(LlmEvaluationBudget.BudgetExceededException.class);
            assertThat(requests).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preflightUsesActualLocalProviderAndSkipsFormalReleaseRouting() throws Exception {
        var provider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        var rules = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            byte[] body = """
                {"choices":[{"message":{"content":"{\\"riskLevel\\":\\"LOW\\",\\"findings\\":[]}"}}],
                 "usage":{"prompt_tokens":321,"completion_tokens":45,"total_tokens":366}}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        try {
            var settings = llmSettings(99, 700, 4, 450, "http://127.0.0.1:" + server.getAddress().getPort());
            var diff = new PullRequestDiff("fixture", "repo", 0, List.of(file("Example.java", 1, 0)));
            when(rules.review(any(PullRequestDiff.class), any(ReviewDeadline.class)))
                .thenReturn(ReviewResult.completed("INFO", List.of()));
            var releases = org.mockito.Mockito.mock(com.repoguard.agent.review.quality.LlmModelReleaseService.class);
            var runner = reviewer(provider, rules, null, null);
            var releaseField = LlmPullRequestReviewer.class.getDeclaredField("modelReleaseService");
            releaseField.setAccessible(true); releaseField.set(runner, releases);
            var budget = new LlmEvaluationBudget(32_000, new BigDecimal("0.10"));
            var result = runner.reviewForPreflight(new ReviewTask(), diff, ReviewDeadline.unlimited(), settings, budget);
            assertThat(result.llmStatus()).isEqualTo("COMPLETED");
            assertThat(result.llmParseStatus()).isEqualTo("parsed");
            assertThat(result.llmTotalTokens()).isEqualTo(366);
            assertThat(budget.accountedTokens()).isEqualTo(366);
            assertThat(budget.accountedCost()).isLessThanOrEqualTo(new BigDecimal("0.10"));
            assertThat(calls).hasValue(1);
            org.mockito.Mockito.verifyNoInteractions(provider, releases);
        } finally { server.stop(0); }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readRequestBody(java.io.InputStream body) throws java.io.IOException {
        return (Map<String, Object>) (Map<?, ?>) new ObjectMapper().readValue(body, Map.class);
    }

    @Test
    void reviewClassifiesHttpErrorBeforeParsingLlmResponse() throws Exception {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] response = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReviewPolicySettings settings = llmSettings(
                99,
                700,
                4,
                450,
                "http://127.0.0.1:" + server.getAddress().getPort()
            );
            PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of());

            when(reviewPolicyProvider.getSettings()).thenReturn(settings);
            when(ruleBasedReviewer.review(diff)).thenReturn(ReviewResult.completed("LOW", List.of()));

            ReviewResult result = reviewer(
                reviewPolicyProvider,
                ruleBasedReviewer,
                null,
                null
            ).review(new ReviewTask(), diff);

            assertThat(result.llmStatus()).isEqualTo("FALLBACK");
            assertThat(result.statusDetail()).contains("llm_rate_limited", "status=429");
            assertThat(result.riskLevel()).isEqualTo("INFO");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reviewClassifiesAuthFailureBeforeParsingResponse() throws Exception {
        ReviewResult result = reviewAgainstHttpStatus(
            401,
            "application/json",
            "{\"error\":\"invalid api_key sk-secret123456789\",\"token\":\"Bearer raw-token-value\"}"
        );

        assertThat(result.llmStatus()).isEqualTo("FALLBACK");
        assertThat(result.statusDetail()).contains("llm_auth_failed", "status=401");
        assertThat(result.statusDetail()).doesNotContain("Unable to parse LLM HTTP response");
        assertThat(result.statusDetail()).doesNotContain("sk-secret123456789", "raw-token-value");
    }

    @Test
    void reviewClassifiesServerFailureWithNonJsonBodyBeforeParsing() throws Exception {
        ReviewResult result = reviewAgainstHttpStatus(
            500,
            "text/html",
            "<html>upstream unavailable</html>"
        );

        assertThat(result.llmStatus()).isEqualTo("FALLBACK");
        assertThat(result.statusDetail()).contains(
            "llm_service_unavailable",
            "status=500",
            "responseBody=<html>upstream unavailable</html>"
        );
    }

    @Test
    void reviewFallsBackOnlyFailedChunksToRules() {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        ReviewPolicySettings settings = llmSettings();
        List<PullRequestDiff> reviewedChunks = new ArrayList<>();
        PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of(
            file("src/main/resources/db/migration/V22__risk.sql", 180, 20),
            file("src/main/resources/application-prod.yml", 20, 5),
            file("src/main/java/com/repoguard/agent/service/A.java", 110, 30),
            file("src/main/java/com/repoguard/agent/service/B.java", 120, 30),
            file("src/main/java/com/repoguard/agent/service/C.java", 130, 30),
            file("src/main/java/com/repoguard/agent/service/D.java", 140, 30),
            file("src/main/java/com/repoguard/agent/service/E.java", 150, 30)
        ));

        when(reviewPolicyProvider.getSettings()).thenReturn(settings);
        when(ruleBasedReviewer.review(any(PullRequestDiff.class))).thenAnswer(invocation -> {
            PullRequestDiff reviewedDiff = invocation.getArgument(0);
            String matchedFile = reviewedDiff.files().stream()
                .map(PullRequestChangedFile::filename)
                .filter(file -> file.contains("service/C.java"))
                .findFirst()
                .orElse(null);
            if (matchedFile != null) {
                return ReviewResult.completed(
                    "MEDIUM",
                    List.of(new ReviewFindingResult(
                        "MEDIUM",
                        "RULE",
                        "RG-CONFIG-001",
                        matchedFile,
                        1,
                        "Config fallback finding",
                        "Review production config"
                    ))
                );
            }
            return ReviewResult.completed("INFO", List.of());
        });

        ReviewResult result = new TestableLlmPullRequestReviewer(
            reviewPolicyProvider,
            ruleBasedReviewer,
            reviewedChunks,
            "service/C.java"
        ).review(new ReviewTask(), diff);

        assertThat(result.llmStatus()).isEqualTo("COMPLETED");
        assertThat(result.llmParseStatus()).isEqualTo("partial_fallback");
        assertThat(result.statusDetail()).contains("llmFailureCategories=");
        assertThat(result.riskLevel()).isEqualTo("MEDIUM");
        assertThat(result.findings()).extracting(ReviewFindingResult::source).contains("LLM", "RULE");
        assertThat(result.llmPromptSummary()).contains("chunked=true", "failedChunks=1", "rulesApplied=true");
        assertThat(result.llmPromptTokens()).isEqualTo((reviewedChunks.size() - 1) * 100);
    }

    private ReviewPolicySettings llmSettings() {
        return llmSettings(6, 700, 4, 450);
    }

    private ReviewPolicySettings llmSettings(
        Integer chunkFileThreshold,
        Integer chunkLineThreshold,
        Integer chunkMaxFiles,
        Integer chunkMaxLines
    ) {
        return llmSettings(
            chunkFileThreshold,
            chunkLineThreshold,
            chunkMaxFiles,
            chunkMaxLines,
            "https://llm.example.test"
        );
    }

    private ReviewPolicySettings llmSettings(
        Integer chunkFileThreshold,
        Integer chunkLineThreshold,
        Integer chunkMaxFiles,
        Integer chunkMaxLines,
        String baseUrl
    ) {
        return new ReviewPolicySettings(
            true,
            true,
            "openai",
            "gpt-test",
            baseUrl,
            "llm-key",
            30,
            BigDecimal.valueOf(0.2),
            1024,
            true,
            1,
            chunkFileThreshold,
            chunkLineThreshold,
            chunkMaxFiles,
            chunkMaxLines,
            BigDecimal.valueOf(0.5),
            BigDecimal.valueOf(1.5)
        );
    }

    private PullRequestChangedFile file(String path, int additions, int deletions) {
        return new PullRequestChangedFile(path, "modified", additions, deletions, "@@ patch for " + path);
    }

    private LlmPullRequestReviewer reviewer(
        ReviewPolicyProvider reviewPolicyProvider,
        RuleBasedPullRequestReviewer ruleBasedReviewer,
        RepoGuardMetrics metrics,
        ExternalCallResilience resilience
    ) {
        ObjectMapper objectMapper = new ObjectMapper();
        LlmReviewPromptBuilder promptBuilder = new LlmReviewPromptBuilder();
        RepoGuardMetrics effectiveMetrics = metrics == null
            ? org.mockito.Mockito.mock(RepoGuardMetrics.class)
            : metrics;
        ExternalCallResilience effectiveResilience = resilience == null
            ? passthroughResilience()
            : resilience;
        return new LlmPullRequestReviewer(
            reviewPolicyProvider,
            RestClient.builder(),
            effectiveMetrics,
            effectiveResilience,
            promptBuilder,
            pipeline(ruleBasedReviewer, objectMapper, effectiveMetrics, DiffChunkingTestFixtures.chunker(), promptBuilder),
            responseReader(objectMapper),
            responseExtractor(objectMapper)
        );
    }

    private static ExternalCallResilience passthroughResilience() {
        ExternalCallResilience resilience = org.mockito.Mockito.mock(ExternalCallResilience.class);
        when(resilience.llm(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            java.util.function.Supplier<?> supplier = invocation.getArgument(4);
            return supplier.get();
        });
        return resilience;
    }

    private static ExternalHttpJsonResponseReader responseReader() {
        return responseReader(new ObjectMapper());
    }

    private static ExternalHttpJsonResponseReader responseReader(ObjectMapper objectMapper) {
        return new ExternalHttpJsonResponseReader(objectMapper, new ExternalHttpResponseReader());
    }

    private static LlmChatCompletionResponseExtractor responseExtractor() {
        return responseExtractor(new ObjectMapper());
    }

    private static LlmChatCompletionResponseExtractor responseExtractor(ObjectMapper objectMapper) {
        return new LlmChatCompletionResponseExtractor(objectMapper);
    }

    private static LlmReviewPipeline pipeline(
        RuleBasedPullRequestReviewer ruleBasedReviewer,
        ObjectMapper objectMapper,
        RepoGuardMetrics metrics,
        PullRequestDiffChunker diffChunker,
        LlmReviewPromptBuilder promptBuilder
    ) {
        return new LlmReviewPipeline(
            ruleBasedReviewer,
            promptBuilder,
            new LlmRuleReviewMerger(new RiskLevelRanker()),
            new LlmReviewQualityScorer(),
            new LlmReviewCostEstimator(),
            parser(objectMapper),
            metrics,
            new LlmFallbackReasonClassifier(),
            diffChunker,
            Runnable::run,
            new ReviewPipelineBudgetProperties()
        );
    }

    private static LlmReviewResultParser parser(ObjectMapper objectMapper) {
        return new LlmReviewResultParser(
            objectMapper,
            new LlmReviewJsonExtractor(),
            new LlmReviewSchemaRepairer(objectMapper),
            new LlmReviewFindingMapper(),
            new LlmReviewParseFailureSummarizer()
        );
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void truncatedEvaluationKeepsBilledUsageButDoesNotAcceptTheAnswerOrRetry(boolean exceedsBudget) throws Exception {
        var provider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        var rules = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            byte[] response = """
                {"choices":[{"finish_reason":"length","message":{"content":"private partial output"}}],
                 "usage":{"prompt_tokens":%d,"completion_tokens":20,"total_tokens":%d,
                          "prompt_tokens_details":{"cached_tokens":40}}}
                """.formatted(exceedsBudget ? 100000 : 100, exceedsBudget ? 100020 : 120)
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var settings = llmSettings(99, 700, 4, 450, "http://127.0.0.1:" + server.getAddress().getPort());
            when(provider.getSettings()).thenReturn(settings);
            var diff = new PullRequestDiff("demo", "repo", 67, List.of());
            when(rules.review(any(PullRequestDiff.class), any(ReviewDeadline.class)))
                .thenReturn(ReviewResult.completed("LOW", List.of()));
            when(rules.review(any(PullRequestDiff.class))).thenReturn(ReviewResult.completed("LOW", List.of()));
            var task = new ReviewTask();
            task.setSource("EVALUATION");
            var budget = new LlmEvaluationBudget(100_000, BigDecimal.ONE);
            var limits = new java.util.concurrent.CopyOnWriteArrayList<Truncation>();
            if (exceedsBudget) {
                assertThatThrownBy(() -> reviewer(provider, rules, null, null).reviewForEvaluation(task, diff,
                    ReviewDeadline.unlimited(), "openai", "gpt-test", budget, collectLimits(limits)))
                    .isInstanceOfSatisfying(LlmEvaluationBudget.BudgetExceededException.class, failure -> {
                        assertThat(failure.tokens()).isEqualTo(100020);
                        assertThat(failure.snapshot().cachedInputTokens()).isEqualTo(40);
                    });
                assertThat(calls).hasValue(1);
                assertThat(budget.rejection().phase()).isEqualTo("RECONCILE");
                assertThat(limits).containsExactly(new Truncation("REVIEW", "length", 1024, null, 20, 100000, null, null, null, List.of()));
                return;
            }
            var result = reviewer(provider, rules, null, null).reviewForEvaluation(task, diff,
                ReviewDeadline.unlimited(), "openai", "gpt-test", budget, collectLimits(limits));
            assertThat(limits).containsExactly(new Truncation("REVIEW", "length", 1024, null, 20, 100, null, null, null, List.of()));
            assertThat(result.statusDetail()).contains("llmFailureCategories=llm_response_truncated")
                .doesNotContain("private partial output");
            assertThat(result.findings()).isEmpty();
            assertThat(result.llmTotalTokens()).isEqualTo(120);
            assertThat(result.costSnapshot().cachedInputTokens()).isEqualTo(40);
            assertThat(result.llmEstimatedCost()).isEqualByComparingTo("0.000080");
            assertThat(budget.accountedTokens()).isEqualTo(120);
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extendedDiagnosticReservesExtraOutputOnlyForChunksBeforeHttp() {
        var settings = new ReviewPolicySettings(true, true, "dashscope", "qwen3.7-plus", "http://127.0.0.1:1",
            "test", 30, BigDecimal.ZERO, 1024, true, 1, 99, 700, 4, 450, BigDecimal.ONE, BigDecimal.ONE);
        var reviewer = reviewer(org.mockito.Mockito.mock(ReviewPolicyProvider.class),
            org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class), null, null);
        var builder = new LlmReviewPromptBuilder();
        var task = new ReviewTask();
        var diff = new PullRequestDiff("demo", "repo", 67, List.of());
        var chunk = new PullRequestDiffChunk(1, 2, diff, 1, 3, 2, List.of());
        var ctx = builder.buildContext(diff);
        long input = 1024L + builder.systemPrompt().getBytes(StandardCharsets.UTF_8).length
            + builder.buildPrompt(task, diff, ctx, false).getBytes(StandardCharsets.UTF_8).length;
        for (boolean extended : List.of(false, true)) {
            var budget = new LlmEvaluationBudget(1, BigDecimal.ONE);
            var caller = new LlmEvaluationReviewCaller(reviewer, builder, budget, false, extended, collectLimits(new ArrayList<>()));
            assertThatThrownBy(() -> caller.callChunk(settings, task, chunk, ctx, () -> Long.MAX_VALUE))
                .isInstanceOf(LlmEvaluationBudget.BudgetExceededException.class);
            assertThat(budget.rejection().requiredTokens()).isEqualTo(input + (extended ? 2048 : 1024) + 10);
            assertThat(budget.accountedTokens()).isZero();
        }
    }

    @Test
    void qwenReviewReservesMoreAnswerSpaceWithoutChangingTotalOrVerificationLimit() {
        var settings = org.mockito.Mockito.mock(ReviewPolicySettings.class);
        when(settings.llmProvider()).thenReturn("dashscope");
        when(settings.modelName()).thenReturn("qwen3.7-plus");
        var transport = new LlmChatTransport(RestClient.builder(), responseReader(), responseExtractor());
        var capability = new LlmProviderCapability("dashscope", LlmStructuredOutputMode.NONE);
        var review = transport.requestPayload(settings, "system", "prompt", 4096, capability, "chat_completions");
        assertThat(review).containsEntry("thinking_budget", 1024).containsEntry("max_completion_tokens", 4096);
        assertThat(transport.requestPayload(settings, "s", "p", 1200, capability, "high_risk_verification"))
            .containsEntry("thinking_budget", 600);
        for (var mode : List.of(LlmStructuredOutputMode.NONE, LlmProviderCapabilities.forProvider("dashscope").structuredOutputMode())) {
            var chunk = transport.requestPayload(settings, "s", "p", 2048,
                new LlmProviderCapability("dashscope", mode), LlmChatTransport.EXTENDED_CHUNK);
            assertThat(chunk).containsEntry("thinking_budget", 256).containsEntry("max_completion_tokens", 2048);
        }
        assertThat(transport.requestPayload(settings, "s", "p", 2048, capability, "chat_completions"))
            .containsEntry("thinking_budget", 512);
        when(settings.modelName()).thenReturn("other");
        assertThat(transport.requestPayload(settings, "s", "p", 4096, capability, "chat_completions"))
            .doesNotContainKey("thinking_budget").containsEntry("max_tokens", 4096);
    }

    @Test
    void sampleAccountingReplacesPartialUsageWithoutDoubleCountingOrInventingPrices() {
        var sample = new LlmEvaluationReviewCaller(org.mockito.Mockito.mock(LlmPullRequestReviewer.class),
            new LlmReviewPromptBuilder(), new LlmEvaluationBudget(100_000, BigDecimal.ONE));
        var empty = ReviewResult.completed("INFO", List.of());
        sample.recordUsage(new LlmCallResult("", null, null, null));
        assertThat(sample.withRecordedUsage(empty, llmSettings())).isSameAs(empty);
        sample.recordUsage(new LlmCallResult("", 100, 20, 120));
        var first = sample.withRecordedUsage(empty, llmSettings());
        assertThat(sample.withRecordedUsage(first, llmSettings())).isSameAs(first);
        sample.recordUsage(new LlmCallResult("", 25, 5, 30));
        var both = sample.withRecordedUsage(first, llmSettings());
        var denied = new LlmEvaluationBudget.BudgetExceededException();
        sample.captureUsage(denied, llmSettings());
        assertThat(denied.tokens()).isEqualTo(150);
        assertThat(denied.snapshot().estimatedAmount()).isEqualByComparingTo("0.000100");
        assertThat(both.llmTotalTokens()).isEqualTo(150);
        assertThat(both.llmEstimatedCost()).isEqualByComparingTo("0.000100");
        sample.recordUsage(new LlmCallResult("", null, null, 10));
        var incomplete = sample.withRecordedUsage(both, llmSettings());
        assertThat(incomplete.llmTotalTokens()).isEqualTo(160);
        assertThat(incomplete.llmEstimatedCost()).isNull();
    }

    private LlmPullRequestReviewer.TruncationListener collectLimits(List<Truncation> limits) {
        return (stage, reason, limit, thinking, output, input, index, total, lines, chunk) ->
            limits.add(new Truncation(stage, reason, limit, thinking, output, input, index, total, lines, List.of()));
    }

    @Test
    void chunkAndVerificationTruncationsUseSeparateStageLabels() {
        var mock = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        var settings = llmSettings();
        var limits = new java.util.ArrayList<Truncation>();
        var caller = new LlmEvaluationReviewCaller(mock, new LlmReviewPromptBuilder(),
            new LlmEvaluationBudget(100000, BigDecimal.ONE), true, false, collectLimits(limits));
        var task = new ReviewTask();
        var diff = new PullRequestDiff("demo", "repo", 67, List.of());
        var ctx = new LlmReviewPromptBuilder().buildContext(diff);
        var candidate = new ReviewFindingResult("HIGH", "LLM", "id", "A.java", 12, "finding", "fix");
        var sinks = org.mockito.ArgumentCaptor.forClass(LlmChatTransport.UsageSink.class);
        caller.callChunk(settings, task, new PullRequestDiffChunk(2, 3, diff, 1, 9, 4, List.of()), ctx, () -> Long.MAX_VALUE);
        caller.callChunk(settings, task, new PullRequestDiffChunk(1, 3, diff, 1, 3, 2, List.of()), ctx, () -> Long.MAX_VALUE);
        caller.verifyHighRisk(settings, task, diff, candidate, ctx);
        org.mockito.Mockito.verify(mock, org.mockito.Mockito.times(2)).reviewChat(any(), any(), org.mockito.ArgumentMatchers.contains("review-prompt-v5-compact-v1"), any(), any(), sinks.capture());
        org.mockito.Mockito.verify(mock).verificationChat(any(), any(), any(), any(), any(), any(), any(), sinks.capture());
        var usage = new LlmCallResult("", 100, null, null);
        sinks.getAllValues().get(1).record(usage, "length", 1024, 256);
        assertThatThrownBy(() -> caller.callChunk(settings, task,
            new PullRequestDiffChunk(3, 3, diff, 1, 2, 3, List.of()), ctx, () -> Long.MAX_VALUE))
            .isInstanceOf(com.repoguard.agent.external.ExternalCallException.class);
        assertThatThrownBy(() -> caller.verifyHighRisk(settings, task, diff, candidate, ctx))
            .isInstanceOf(com.repoguard.agent.external.ExternalCallException.class);
        org.mockito.Mockito.verifyNoMoreInteractions(mock);
        sinks.getAllValues().getFirst().record(usage, "max_tokens", 4096, 1024);
        sinks.getValue().record(usage, "max_output_tokens", 1200, 600);
        sinks.getValue().record(usage, null, 1200, 600);
        assertThat(limits).containsExactly(
            new Truncation("CHUNK", "length", 1024, 256, null, 100, 1, 3, 5, List.of()),
            new Truncation("CHUNK", "max_tokens", 4096, 1024, null, 100, 2, 3, 13, List.of()),
            new Truncation("VERIFICATION", "max_output_tokens", 1200, 600, null, 100, null, null, null, List.of()));
    }

    private ReviewResult reviewAgainstHttpStatus(int statusCode, String contentType, String responseBody) throws Exception {
        ReviewPolicyProvider reviewPolicyProvider = org.mockito.Mockito.mock(ReviewPolicyProvider.class);
        RuleBasedPullRequestReviewer ruleBasedReviewer = org.mockito.Mockito.mock(RuleBasedPullRequestReviewer.class);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] response = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(statusCode, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ReviewPolicySettings settings = llmSettings(
                99,
                700,
                4,
                450,
                "http://127.0.0.1:" + server.getAddress().getPort()
            );
            PullRequestDiff diff = new PullRequestDiff("repo-guard-demo", "spring-boot-demo", 512, List.of());

            when(reviewPolicyProvider.getSettings()).thenReturn(settings);
            when(ruleBasedReviewer.review(diff)).thenReturn(ReviewResult.completed("LOW", List.of()));

            return reviewer(
                reviewPolicyProvider,
                ruleBasedReviewer,
                null,
                null
            ).review(new ReviewTask(), diff);
        } finally {
            server.stop(0);
        }
    }

    private static class TestableLlmPullRequestReviewer extends LlmPullRequestReviewer {

        private final List<PullRequestDiff> reviewedChunks;
        private final String failingFilePart;

        TestableLlmPullRequestReviewer(
            ReviewPolicyProvider reviewPolicyProvider,
            RuleBasedPullRequestReviewer ruleBasedReviewer,
            List<PullRequestDiff> reviewedChunks
        ) {
            this(reviewPolicyProvider, ruleBasedReviewer, reviewedChunks, null);
        }

        TestableLlmPullRequestReviewer(
            ReviewPolicyProvider reviewPolicyProvider,
            RuleBasedPullRequestReviewer ruleBasedReviewer,
            List<PullRequestDiff> reviewedChunks,
            String failingFilePart
        ) {
            this(
                reviewPolicyProvider,
                ruleBasedReviewer,
                reviewedChunks,
                failingFilePart,
                org.mockito.Mockito.mock(RepoGuardMetrics.class)
            );
        }

        private TestableLlmPullRequestReviewer(
            ReviewPolicyProvider reviewPolicyProvider,
            RuleBasedPullRequestReviewer ruleBasedReviewer,
            List<PullRequestDiff> reviewedChunks,
            String failingFilePart,
            RepoGuardMetrics metrics
        ) {
            super(
                reviewPolicyProvider,
                RestClient.builder(),
                metrics,
                passthroughResilience(),
                new LlmReviewPromptBuilder(),
                pipeline(
                    ruleBasedReviewer,
                    new ObjectMapper(),
                    metrics,
                    DiffChunkingTestFixtures.chunker(),
                    new LlmReviewPromptBuilder()
                ),
                responseReader(),
                responseExtractor()
            );
            this.reviewedChunks = reviewedChunks;
            this.failingFilePart = failingFilePart;
        }

        @Override
        public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff) {
            reviewedChunks.add(diff);
            String firstFile = diff.files().isEmpty() ? "unknown" : diff.files().getFirst().filename();
            boolean shouldFail = failingFilePart != null
                && diff.files().stream().map(PullRequestChangedFile::filename).anyMatch(file -> file.contains(failingFilePart));
            if (shouldFail) {
                throw new IllegalStateException("chunk llm unavailable");
            }
            String riskLevel = firstFile.contains("security") || firstFile.endsWith(".sql") ? "HIGH" : "LOW";
            String content = """
                {
                  "riskLevel": "%s",
                  "findings": [
                    {
                      "severity": "%s",
                      "filePath": "%s",
                      "lineNumber": 12,
                      "message": "Chunk finding",
                      "recommendation": "Review this chunk"
                    }
                  ]
                }
                """.formatted(riskLevel, riskLevel, firstFile);
            return new LlmCallResult(content, 100, 20, 120);
        }

        @Override
        public LlmCallResult callLlm(
            ReviewPolicySettings settings,
            ReviewTask task,
            PullRequestDiff diff,
            LlmReviewContext context
        ) {
            return callLlm(settings, task, diff);
        }

        @Override
        public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
            LlmReviewContext context, java.util.function.LongSupplier remaining) {
            return callLlm(settings, task, diff);
        }
    }
}
