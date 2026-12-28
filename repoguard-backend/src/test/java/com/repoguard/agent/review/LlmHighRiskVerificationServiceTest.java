package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.config.LlmVerificationProperties;
import com.repoguard.agent.entity.ReviewTask;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class LlmHighRiskVerificationServiceTest {

    @Test
    void verifiedCandidateRemainsCommentOnlyAndCannotSelfBlockByDefault() {
        StubCaller caller = new StubCaller(true, result(verifiedJson(), 30, 10, 40));
        LlmHighRiskVerificationOutcome outcome = service(new LlmVerificationProperties()).verify(
            context(caller),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            activeBudget()
        );

        ReviewFindingResult finding = outcome.review().findings().getFirst();
        assertThat(finding.verificationStatus()).isEqualTo("VERIFIED");
        assertThat(finding.severity()).isEqualTo("HIGH");
        assertThat(finding.confidence()).isEqualTo("HIGH");
        assertThat(finding.enforcementMode()).isEqualTo("COMMENT");
        assertThat(finding.blockingCandidate()).isTrue();
        assertThat(finding.isBlocking()).isFalse();
        assertThat(outcome.review().riskLevel()).isEqualTo("MEDIUM");
        assertThat(outcome.verificationUsage()).isEqualTo(result(verifiedJson(), 30, 10, 40));
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(1, 1, 0, 0));
        assertThat(caller.verificationCalls).isEqualTo(1);
    }

    @Test
    void serverBlockModeRequiresAllVerifiedHighConfidenceGates() {
        LlmVerificationProperties properties = new LlmVerificationProperties();
        properties.setEnforcementMode("BLOCK");
        StubCaller caller = new StubCaller(true, result(verifiedJson(), 1, 1, 2));

        LlmHighRiskVerificationOutcome outcome = service(properties).verify(
            context(caller),
            diff(),
            ReviewResult.completed("CRITICAL", List.of(candidate("CRITICAL"))),
            activeBudget()
        );

        ReviewFindingResult finding = outcome.review().findings().getFirst();
        assertThat(finding.isBlocking()).isTrue();
        assertThat(finding.enforcementMode()).isEqualTo("BLOCK");
        assertThat(finding.policyReason()).isEqualTo("llm_verified_server_block_policy_satisfied");
        assertThat(outcome.review().riskLevel()).isEqualTo("CRITICAL");
    }

    @Test
    void observeStrategySnapshotCapsADeploymentConfiguredForBlock() {
        LlmVerificationProperties properties = new LlmVerificationProperties();
        properties.setEnforcementMode("BLOCK");
        StubCaller caller = new StubCaller(true, result(verifiedJson(), 1, 1, 2));
        ReviewStrategyRelease observeRelease = new ReviewStrategyRelease(
            17,
            1,
            LlmReviewVersions.PROMPT,
            LlmReviewVersions.CONTEXT,
            LlmReviewVersions.SCHEMA,
            LlmReviewVersions.VERIFIER,
            ServerRiskAggregator.VERSION,
            EnforcementMode.OBSERVE,
            true
        );

        LlmHighRiskVerificationOutcome outcome = service(properties).verify(
            context(caller, settings(observeRelease)),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            activeBudget()
        );

        ReviewFindingResult finding = outcome.review().findings().getFirst();
        assertThat(finding.verificationStatus()).isEqualTo("VERIFIED");
        assertThat(finding.enforcementMode()).isEqualTo("OBSERVE");
        assertThat(finding.isBlocking()).isFalse();
    }

    @Test
    void rejectedOrProtectedCandidateIsRemovedFromReviewOutput() {
        StubCaller caller = new StubCaller(
            true,
            result(rejectedJson(), 2, 1, 3),
            result(protectedJson(), 2, 1, 3)
        );

        LlmHighRiskVerificationOutcome outcome = service(new LlmVerificationProperties()).verify(
            context(caller),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"), candidate("CRITICAL"))),
            activeBudget()
        );

        assertThat(outcome.review().findings()).isEmpty();
        assertThat(outcome.review().riskLevel()).isEqualTo("INFO");
        assertThat(caller.removals).hasSize(2);
        assertThat(caller.removals.getFirst().verdict()).isEqualTo(LlmHighRiskVerificationDecision.Verdict.REJECTED);
        assertThat(caller.removals.getLast().protectionPresent()).isTrue();
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(2, 0, 2, 0));
        assertThat(outcome.verificationUsage().totalTokens()).isEqualTo(6);
    }

    @Test
    void recordingFailureDoesNotRestoreRejectedFindings() {
        var caller = new StubCaller(true, result(rejectedJson(), 2, 1, 3));
        caller.failRecording = true;
        var outcome = service(new LlmVerificationProperties()).verify(context(caller), diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))), activeBudget());
        assertThat(outcome.review().findings()).isEmpty();
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(1, 0, 1, 0));
    }

    @Test
    void uncertainCandidateRemainsObservableInsteadOfBeingSilentlyDropped() {
        StubCaller caller = new StubCaller(true, result(uncertainJson(), 2, 1, 3));

        LlmHighRiskVerificationOutcome outcome = service(new LlmVerificationProperties()).verify(
            context(caller),
            diff(),
            ReviewResult.completed("MEDIUM", List.of(candidate("MEDIUM"))),
            activeBudget()
        );

        assertThat(outcome.review().findings()).singleElement().satisfies(finding -> {
            assertThat(caller.removals).isEmpty();
            assertThat(finding.verificationStatus()).isEqualTo("UNCERTAIN");
            assertThat(finding.enforcementMode()).isEqualTo("OBSERVE");
        });
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(1, 0, 1, 0));
    }

    @Test
    void malformedOrUnsupportedVerificationDegradesWithoutDiscardingFinding() {
        StubCaller malformed = new StubCaller(true, result("{\"verdict\":\"VERIFIED\"}", 3, 1, 4));
        LlmHighRiskVerificationOutcome malformedOutcome = service(new LlmVerificationProperties()).verify(
            context(malformed),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            activeBudget()
        );

        assertThat(malformedOutcome.review().findings()).hasSize(1);
        assertThat(malformedOutcome.review().findings().getFirst().verificationStatus()).isEqualTo("UNAVAILABLE");
        assertThat(malformedOutcome.review().findings().getFirst().severity()).isEqualTo("MEDIUM");
        assertThat(malformedOutcome.summary()).isEqualTo(new LlmVerificationSummary(1, 0, 0, 1));
        assertThat(malformedOutcome.verificationUsage().totalTokens()).isEqualTo(4);

        StubCaller unsupported = new StubCaller(false);
        LlmHighRiskVerificationOutcome unsupportedOutcome = service(new LlmVerificationProperties()).verify(
            context(unsupported),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            activeBudget()
        );
        assertThat(unsupportedOutcome.review().findings().getFirst().verificationStatus()).isEqualTo("UNAVAILABLE");
        assertThat(unsupportedOutcome.summary()).isEqualTo(new LlmVerificationSummary(0, 0, 0, 1));
        assertThat(unsupported.verificationCalls).isZero();
    }

    @Test
    void spendsOneSlotOnTheCriticalCandidateWithoutReorderingTheReport() {
        var properties = new LlmVerificationProperties();
        properties.setMaxCandidates(1);
        var caller = new StubCaller(true, result(verifiedJson(), 30, 10, 40));
        var review = ReviewResult.completed("CRITICAL", List.of(candidate("HIGH"), candidate("CRITICAL"),
            candidate("CRITICAL")));
        var outcome = service(properties).verify(context(caller), diff(), review, activeBudget());
        assertThat(caller.attempts).containsExactly("CRITICAL");
        assertThat(outcome.review().findings()).extracting(ReviewFindingResult::verificationStatus)
            .containsExactly("LIMIT_EXCEEDED", "VERIFIED", "LIMIT_EXCEEDED");
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(1, 1, 0, 2));
        assertThat(outcome.verificationUsage().totalTokens()).isEqualTo(40);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void laterCriticalChunkWinsRegardlessOfCompletionOrder(boolean reversed) {
        var properties = new LlmVerificationProperties();
        properties.setMaxCandidates(1);
        var first = diff();
        var caller = new StubCaller(true, result(verifiedJson(), 30, 10, 40)) {
            @Override public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff slice) {
                return new LlmCallResult(slice == first ? "HIGH" : "CRITICAL", 100, 10, 110);
            }
            @Override public ReviewResult parseReview(LlmReviewResultParser parser, String severity) {
                return ReviewResult.completed(severity, List.of(candidate(severity)));
            }
        };
        var scorer = new LlmReviewQualityScorer() {
            @Override ReviewResult score(ReviewResult raw, PullRequestDiff slice, LlmReviewContext prompt) {
                return raw;
            }
        };
        var queue = new ArrayDeque<Runnable>();
        java.util.concurrent.Executor executor = work -> {
            if (!reversed) {
                work.run();
            } else if (queue.isEmpty()) {
                queue.add(work);
            } else {
                work.run();
                queue.remove().run();
            }
        };
        var aggregator = new LlmChunkReviewAggregator(new LlmReviewPromptBuilder(),
            new LlmRuleReviewMerger(new RiskLevelRanker()), scorer, new LlmReviewCostEstimator(),
            org.mockito.Mockito.mock(com.repoguard.agent.observability.RepoGuardMetrics.class),
            executor, 2, 2, service(properties), new ReviewPipelineBudgetProperties());
        var chunks = List.of(new PullRequestDiffChunk(1, 2, first, 1, 1, 0, List.of()),
            new PullRequestDiffChunk(2, 2, diff(), 1, 1, 0, List.of()));
        var result = aggregator.aggregate(context(caller), diff(), chunks, null, activeBudget());
        assertThat(caller.attempts).containsExactly("CRITICAL");
        assertThat(result.llmTotalTokens()).isEqualTo(260);
        assertThat(result.costSnapshot().costSource()).doesNotEndWith("_PARTIAL");

        // No second verification response: preserve known initial usage but do not report a complete estimate.
        var incomplete = aggregator.aggregate(context(caller), diff(), chunks, null, activeBudget());
        assertThat(caller.attempts).containsExactly("CRITICAL", "CRITICAL");
        assertThat(incomplete.llmTotalTokens()).isEqualTo(220);
        assertThat(incomplete.costSnapshot().costSource()).endsWith("_PARTIAL");
    }

    @Test
    void mixedSlicesKeepTiesAndUsageInSourceOrderWhenTheCriticalCandidateIsRejected() {
        var properties = new LlmVerificationProperties();
        properties.setMaxCandidates(2);
        var caller = new StubCaller(true, result(rejectedJson(), 10, 5, 15), result(verifiedJson(), 30, 10, 40));
        var reviews = List.of(ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            ReviewResult.completed("CRITICAL", List.of(candidate("HIGH"), candidate("CRITICAL"))));
        var results = service(properties).verifyBatch(context(caller), diff(), reviews, activeBudget());
        assertThat(caller.attempts).containsExactly("CRITICAL", "HIGH");
        assertThat(results.getFirst().verificationUsage().totalTokens()).isEqualTo(40);
        assertThat(results.getFirst().review().findings().getFirst().verificationStatus()).isEqualTo("VERIFIED");
        assertThat(results.getLast().verificationUsage().totalTokens()).isEqualTo(15);
        assertThat(results.getLast().review().findings()).extracting(ReviewFindingResult::verificationStatus)
            .containsExactly("LIMIT_EXCEEDED");
        assertThat(results.getLast().summary()).isEqualTo(new LlmVerificationSummary(1, 0, 1, 1));
    }

    @Test
    void budgetExpiringDuringCriticalVerificationStopsFurtherCallsAndPreservesEvidence() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var budget = ReviewBudget.startingAt(0, Duration.ofNanos(100), clock::get);
        var caller = new StubCaller(true, result(verifiedJson(), 30, 10, 40)) {
            @Override public LlmCallResult verifyHighRisk(ReviewPolicySettings settings, ReviewTask task,
                PullRequestDiff diff, ReviewFindingResult candidate, LlmReviewContext context) {
                clock.set(100);
                return super.verifyHighRisk(settings, task, diff, candidate, context);
            }
        };
        var review = ReviewResult.completed("CRITICAL", List.of(candidate("HIGH"), candidate("CRITICAL")));
        var outcome = service(new LlmVerificationProperties()).verify(context(caller), diff(), review, budget);
        assertThat(caller.attempts).containsExactly("CRITICAL");
        assertThat(outcome.review().findings()).extracting(ReviewFindingResult::verificationStatus)
            .containsExactly("UNAVAILABLE", "VERIFIED");
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(1, 1, 0, 1));
    }

    @Test
    void knownAdmissionDenialDoesNotImplyUnreportedProviderUsage() {
        var caller = new StubCaller(true) {
            @Override public LlmCallResult verifyHighRisk(ReviewPolicySettings settings, ReviewTask task,
                PullRequestDiff diff, ReviewFindingResult candidate, LlmReviewContext context) {
                throw new LlmUsageBudgetLedger.AdmissionDeniedException("llm_task_budget_exhausted");
            }
        };
        var outcome = service(new LlmVerificationProperties()).verify(context(caller), diff(),
            ReviewResult.completed("CRITICAL", List.of(candidate("CRITICAL"))), activeBudget());
        assertThat(outcome.summary()).isEqualTo(new LlmVerificationSummary(1, 0, 0, 1));
        assertThat(outcome.verificationUsage()).isNull();
    }

    @Test
    void concurrentReservationsNeverExceedTheReviewLimit() throws Exception {
        var budget = activeBudget();
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var reservations = java.util.stream.IntStream.range(0, 32).mapToObj(index ->
                workers.submit(() -> {
                    start.await();
                    return budget.reserveVerification(4);
                })).toList();
            start.countDown();
            int accepted = 0;
            for (var future : reservations) {
                if (future.get(5, java.util.concurrent.TimeUnit.SECONDS)) accepted++;
            }
            assertThat(accepted).isEqualTo(4);
            assertThat(budget.reserveVerification(4)).isFalse();
        }
    }

    @Test
    void verificationLimitIsSharedAcrossSlicesButIndependentAcrossReviews() {
        var properties = new LlmVerificationProperties();
        properties.setMaxCandidates(1);
        var verifier = service(properties);
        var caller = new StubCaller(true, result(verifiedJson(), 1, 1, 2), result(verifiedJson(), 1, 1, 2));
        var review = ReviewResult.completed("HIGH", List.of(candidate("HIGH")));
        var budget = activeBudget();
        verifier.verify(context(caller), diff(), review, budget);
        var later = verifier.verify(context(caller), diff(), review, budget);
        assertThat(caller.verificationCalls).isEqualTo(1);
        assertThat(later.review().findings().getFirst().verificationStatus()).isEqualTo("LIMIT_EXCEEDED");
        verifier.verify(context(caller), diff(), review, activeBudget());
        assertThat(caller.verificationCalls).isEqualTo(2);
    }

    @Test
    void disabledBudgetAndCandidateLimitAreFailClosedObservations() {
        LlmVerificationProperties disabledProperties = new LlmVerificationProperties();
        disabledProperties.setEnabled(false);
        StubCaller disabledCaller = new StubCaller(true, result(verifiedJson(), 1, 1, 2));
        LlmHighRiskVerificationOutcome disabled = service(disabledProperties).verify(
            context(disabledCaller),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            activeBudget()
        );
        assertThat(disabled.review().findings().getFirst().verificationStatus()).isEqualTo("UNAVAILABLE");
        assertThat(disabledCaller.verificationCalls).isZero();

        LlmVerificationProperties limitedProperties = new LlmVerificationProperties();
        limitedProperties.setMaxCandidates(1);
        StubCaller limitedCaller = new StubCaller(true, result(verifiedJson(), 1, 1, 2));
        LlmHighRiskVerificationOutcome limited = service(limitedProperties).verify(
            context(limitedCaller),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"), candidate("HIGH"))),
            activeBudget()
        );
        assertThat(limited.review().findings()).extracting(ReviewFindingResult::verificationStatus)
            .containsExactly("VERIFIED", "LIMIT_EXCEEDED");
        assertThat(limitedCaller.verificationCalls).isEqualTo(1);

        StubCaller budgetCaller = new StubCaller(true, result(verifiedJson(), 1, 1, 2));
        LlmHighRiskVerificationOutcome exhausted = service(new LlmVerificationProperties()).verify(
            context(budgetCaller),
            diff(),
            ReviewResult.completed("HIGH", List.of(candidate("HIGH"))),
            ReviewBudget.startingAt(0, Duration.ZERO, () -> 0)
        );
        assertThat(exhausted.review().findings().getFirst().verificationStatus()).isEqualTo("UNAVAILABLE");
        assertThat(budgetCaller.verificationCalls).isZero();
    }

    private LlmHighRiskVerificationService service(LlmVerificationProperties properties) {
        ObjectMapper objectMapper = new ObjectMapper();
        return new LlmHighRiskVerificationService(
            properties,
            new LlmHighRiskVerificationParser(objectMapper, new LlmReviewJsonExtractor()),
            new FindingPolicyResolver(),
            new ServerRiskAggregator()
        );
    }

    private ReviewPipelineContext context(LlmReviewCaller caller) {
        return context(caller, settings());
    }

    private ReviewPipelineContext context(LlmReviewCaller caller, ReviewPolicySettings settings) {
        return new ReviewPipelineContext(
            new ReviewTask(),
            diff(),
            settings,
            "prompt",
            System.nanoTime(),
            caller,
            LlmReviewContext.legacy()
        );
    }

    private ReviewFindingResult candidate(String severity) {
        return new ReviewFindingResult(
            severity,
            "LLM",
            null,
            "src/AdminController.java",
            12,
            "New administrative route lacks authorization",
            "Require an administrative role",
            "HIGH",
            "The added route invokes the write handler without a role guard",
            "Unauthorized state change",
            "Add @RequireRole(\"ADMIN\")",
            false,
            "SECURITY",
            "COMMENT",
            "llm_candidate_requires_adversarial_verification",
            "MISSING_AUTHORIZATION",
            "An unauthenticated caller can reach the route",
            List.of("src/SecurityConfig.java"),
            true,
            "PENDING"
        );
    }

    private PullRequestDiff diff() {
        return new PullRequestDiff(
            "octocat",
            "Hello-World",
            1,
            "head-a",
            List.of(new PullRequestChangedFile(
                "src/AdminController.java",
                "modified",
                1,
                0,
                "@@ -11,0 +12,1 @@\n+public void update() {}"
            ))
        );
    }

    private ReviewPolicySettings settings() {
        return new ReviewPolicySettings(
            true,
            true,
            "openai",
            "gpt-test",
            "https://llm.example.test",
            "llm-key",
            30,
            BigDecimal.valueOf(0.2),
            1024,
            true,
            1,
            99,
            700,
            4,
            450,
            BigDecimal.ONE,
            BigDecimal.valueOf(4)
        );
    }

    private ReviewPolicySettings settings(ReviewStrategyRelease release) {
        ReviewPolicySettings base = settings();
        return new ReviewPolicySettings(
            base.exists(),
            base.llmEnabled(),
            base.llmProvider(),
            base.modelName(),
            base.baseUrl(),
            base.apiKey(),
            base.timeoutSeconds(),
            base.temperature(),
            base.maxTokens(),
            base.fallbackToRules(),
            base.workerConcurrency(),
            base.chunkFileThreshold(),
            base.chunkLineThreshold(),
            base.chunkMaxFiles(),
            base.chunkMaxLines(),
            base.inputTokenPricePerMillion(),
            base.outputTokenPricePerMillion(),
            release
        );
    }

    private ReviewBudget activeBudget() {
        return ReviewBudget.startingAt(0, Duration.ofSeconds(1), () -> 0);
    }

    private LlmCallResult result(String content, int prompt, int completion, int total) {
        return new LlmCallResult(content, prompt, completion, total);
    }

    private String verifiedJson() {
        return decisionJson("VERIFIED", true, true, true, false, "none", "HIGH");
    }

    private String rejectedJson() {
        return decisionJson("REJECTED", false, false, true, false, "none", "HIGH");
    }

    private String protectedJson() {
        return decisionJson("VERIFIED", true, true, true, true, "Class-level role guard", "HIGH");
    }

    private String uncertainJson() {
        return decisionJson("UNCERTAIN", true, false, true, false, "none", "MEDIUM");
    }

    private String decisionJson(
        String verdict,
        boolean evidenceSupported,
        boolean preconditionsSatisfied,
        boolean addedLineValid,
        boolean protectionPresent,
        String protection,
        String confidence
    ) {
        return """
            {
              "schemaVersion": "finding-verifier-v2",
              "verdict": "%s",
              "evidenceSupported": %s,
              "preconditionsSatisfied": %s,
              "addedLineValid": %s,
              "protectionPresent": %s,
              "existingProtection": "%s",
              "confidence": "%s",
              "reason": "adversarial verification result"
            }
            """.formatted(
                verdict,
                evidenceSupported,
                preconditionsSatisfied,
                addedLineValid,
                protectionPresent,
                protection,
                confidence
            );
    }

    private static class StubCaller implements LlmReviewCaller {
        final List<String> attempts = new java.util.ArrayList<>();

        private final boolean supported;
        private final Queue<LlmCallResult> results;
        private int verificationCalls;
        private boolean failRecording;
        private final List<LlmHighRiskVerificationDecision> removals = new java.util.ArrayList<>();
        @Override public void removed(ReviewFindingResult row, LlmHighRiskVerificationDecision decision) {
            if (failRecording) throw new IllegalStateException("test recorder failure");
            removals.add(decision);
        }

        private StubCaller(boolean supported, LlmCallResult... results) {
            this.supported = supported;
            this.results = new ArrayDeque<>(List.of(results));
        }

        @Override
        public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff) {
            throw new UnsupportedOperationException("Candidate generation is outside this test");
        }

        @Override
        public boolean supportsHighRiskVerification() {
            return supported;
        }

        @Override
        public LlmCallResult verifyHighRisk(
            ReviewPolicySettings settings,
            ReviewTask task,
            PullRequestDiff diff,
            ReviewFindingResult candidate,
            LlmReviewContext context
        ) {
            verificationCalls++;
            attempts.add(candidate.severity());
            return results.remove();
        }
    }
}
