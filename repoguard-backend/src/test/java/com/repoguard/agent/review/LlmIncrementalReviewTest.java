package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.review.LlmChunkReviewAggregator.LlmIncrementalReview;
import com.repoguard.agent.observability.RepoGuardMetrics;
import com.repoguard.agent.tenancy.TenantContext;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class LlmIncrementalReviewTest {
    private static final String FIRST = "a".repeat(40);
    private static final String NEXT = "b".repeat(40);
    private static final String CLEAN = """
        {"schemaVersion":"review-schema-v2","riskLevel":"INFO","findings":[]}
        """;
    private final ObjectMapper mapper = new ObjectMapper();
    private final LlmReviewResultParser parser = new LlmReviewResultParser(mapper, new LlmReviewJsonExtractor(),
        new LlmReviewSchemaRepairer(mapper), new LlmReviewFindingMapper(), new LlmReviewParseFailureSummarizer());
    private final LlmReviewPromptBuilder prompts = new LlmReviewPromptBuilder();
    private final AtomicLong clock = new AtomicLong();
    private boolean revoked;
    private final LlmIncrementalReview cache = new LlmIncrementalReview(prompts, clock::get);

    @Test
    void replayMatchesColdReviewAfterFixAndNewRegressionAndReverifiesUnchangedCandidate() {
        try (var _ = TenantContext.withTenant(7L)) {
            var warm = new OfflineCaller(cache);
            var first = replay(warm, FIRST, "read(null)", "read(value)");
            assertThat(first.findings()).extracting(ReviewFindingResult::filePath)
                .containsExactlyInAnyOrder("A.java", "B.java");
            var cold = new OfflineCaller(null);
            var baseline = replay(cold, NEXT, "read(value)", "read(null)");
            var next = replay(warm, NEXT, "read(value)", "read(null)");
            assertThat(next.findings()).extracting(ReviewFindingResult::filePath)
                .containsExactlyInAnyOrder("A.java", "C.java");
            assertThat(next.findings()).isEqualTo(baseline.findings());
            assertThat(next.riskLevel()).isEqualTo(baseline.riskLevel());
            assertThat(next.llmPromptSummary()).contains("reusedChunks=1");
            assertThat(cold.calls).isEqualTo(3);
            assertThat(warm.calls).isEqualTo(5);
            assertThat(warm.verifications).isEqualTo(4);
            assertThat(cold.verifications).isEqualTo(2);
            assertThat(next.llmTotalTokens()).isEqualTo(baseline.llmTotalTokens() - 120);
        }
    }

    @Test
    void restrictsReuseToNewWebhookHeadsInSameTenantAndRechecksRelease() {
        var before = context(FIRST);
        var after = context(NEXT);
        try (var _ = TenantContext.withTenant(7L)) {
            assertThat(reused(before)).isFalse();
            assertThat(reused(before)).isFalse();
            assertThat(reused(after)).isTrue();
            try (var _ = TenantContext.withTenant(8L)) {
                assertThat(reused(after)).isFalse();
            }
            after.task().setTriggerSource("MANUAL");
            assertThat(reused(after)).isFalse();
            after.task().setTriggerSource("GITHUB_WEBHOOK");
            revoked = true;
            assertThatThrownBy(() -> reused(after)).hasMessage("release revoked");
            revoked = false;
            clock.addAndGet(Duration.ofMinutes(11).toNanos());
            assertThat(reused(after)).isFalse();
        }
        assertThat(reused(before)).isFalse();
    }

    @Test
    void invalidatesOnModelTitleSourceOrPolicyChange() {
        try (var _ = TenantContext.withTenant(7L)) {
            assertThat(reused(context(FIRST))).isFalse();
            var next = context(NEXT);
            assertThat(reused(context(next.diff(), next.settings().withModel("other"), next.promptContext()))).isFalse();
            assertThat(reused(context(next.diff(), next.settings(),
                new LlmReviewContext(List.of(), "policy", List.of(), false, 24000, 8)))).isFalse();
            var changed = diff(NEXT, List.of(file("A.java", NEXT, "read(value)\nextra();")));
            assertThat(reused(context(changed, next.settings(), next.promptContext()))).isFalse();
            next.task().setTitle("new title");
            assertThat(reused(next)).isFalse();
            assertThat(reused(context(NEXT))).isTrue();
        }
    }

    @Test
    void bypassesRepairedAndCrossFileResponses() {
        try (var _ = TenantContext.withTenant(7L)) {
            var first = context(FIRST);
            cache.initial(first, first.diff(), parser, () -> new LlmCallResult("{\"findings\":[]}", 100, 20, 120));
            assertThat(reused(context(NEXT))).isFalse();
            var diff = diff(FIRST, List.of(file("A.java", FIRST, "read(null)")));
            var caller = new OfflineCaller(null);
            var call = caller.callLlm(first.settings(), first.task(), diff);
            String related = call.content().replace("[]", "[\"B.java\"]");
            cache.initial(context(diff, first.settings(), first.promptContext()), diff, parser,
                () -> new LlmCallResult(related, 100, 20, 120));
            var next = diff(NEXT, List.of(file("A.java", NEXT, "read(null)")));
            assertThat(reused(context(next, first.settings(), first.promptContext()))).isFalse();
        }
    }

    @Test
    void bypassesUnknownUsageAndStructuredFallback() {
        try (var _ = TenantContext.withTenant(7L)) {
            var first = context(FIRST);
            cache.initial(first, first.diff(), parser, () -> new LlmCallResult(CLEAN, null, null, null));
            assertThat(reused(context(NEXT))).isFalse();
            clock.addAndGet(Duration.ofMinutes(11).toNanos());
            cache.initial(first, first.diff(), parser, () -> new LlmCallResult(CLEAN, 100, 20, 120,
                LlmStructuredOutputStatus.FALLBACK));
            assertThat(reused(context(NEXT))).isFalse();
        }
    }

    private boolean reused(ReviewPipelineContext context) {
        return cache.initial(context, context.diff(), parser, () -> new LlmCallResult(CLEAN, 100, 20, 120))
            .callResult().totalTokens() == 0;
    }

    private ReviewResult replay(OfflineCaller caller, String head, String b, String c) {
        var full = diff(head, List.of(file("A.java", head, "read(null)"), file("B.java", head, b),
            file("C.java", head, c)));
        var chunks = IntStream.range(0, 3).mapToObj(i -> new PullRequestDiffChunk(i + 1, 3,
            diff(head, List.of(full.files().get(i))), 1, 1, 0, List.of())).toList();
        var context = new ReviewPipelineContext(task(head), full, LlmUsageBudgetMathTest.settings(), "summary",
            System.nanoTime(), caller, prompts.buildContext(full));
        return caller.aggregator.aggregate(context, full, chunks, parser,
                ReviewBudget.startingAt(System.nanoTime(), Duration.ofSeconds(30)));
    }

    private ReviewPipelineContext context(String head) {
        return context(diff(head, List.of(file("A.java", head, "read(value)"))),
            LlmUsageBudgetMathTest.settings(), LlmReviewContext.legacy());
    }

    private ReviewPipelineContext context(PullRequestDiff diff, ReviewPolicySettings settings, LlmReviewContext prompt) {
        return new ReviewPipelineContext(task(diff.headSha()), diff, settings, "summary", System.nanoTime(),
            new OfflineCaller(cache), prompt);
    }

    private ReviewTask task(String head) {
        var task = new ReviewTask();
        task.setOrganization("acme");
        task.setRepository("demo");
        task.setPrNumber(7);
        task.setTriggerSource("GITHUB_WEBHOOK");
        task.setCommitSha(head);
        return task;
    }

    private PullRequestDiff diff(String head, List<PullRequestChangedFile> files) {
        return new PullRequestDiff("acme", "demo", 7, head, files);
    }

    private PullRequestChangedFile file(String path, String head, String source) {
        return new PullRequestChangedFile(path, "modified", 1, 0, "@@ -0,0 +1 @@\n+" + source.lines().findFirst().orElseThrow(),
            ChangedFileContext.available(path, head, source));
    }

    private final class OfflineCaller implements LlmReviewCaller {
        private final LlmChunkReviewAggregator aggregator;
        private int calls;
        private int verifications;

        OfflineCaller(LlmIncrementalReview cache) {
            aggregator = new LlmChunkReviewAggregator(prompts, new LlmRuleReviewMerger(new RiskLevelRanker()),
                new LlmReviewQualityScorer(), new LlmReviewCostEstimator(), org.mockito.Mockito.mock(RepoGuardMetrics.class),
                Runnable::run, 64, 2, LlmHighRiskVerificationService.defaults(), cache != null);
        }

        @Override public java.util.function.Consumer<ReviewTask> incrementalReleaseCheck() {
            return task -> {
                if (revoked) throw new IllegalStateException("release revoked");
            };
        }
        @Override public boolean supportsHighRiskVerification() { return true; }

        @Override
        public LlmCallResult callLlm(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff) {
            calls++;
            var file = diff.files().getFirst();
            return new LlmCallResult(file.patch().contains("read(null)") ? """
                {"schemaVersion":"review-schema-v2","riskLevel":"HIGH","findings":[{"severity":"HIGH",
                "relatedFiles":[],"filePath":"%s","lineNumber":1,
                "message":"Reader dereferences a null argument in %s","recommendation":"Pass a valid value",
                "confidence":"HIGH","evidence":"read(null)","issueType":"NULL_POINTER","impact":"Request fails",
                "preconditions":"Reader dereferences its argument","reviewDimension":"CORRECTNESS"}]}
                """.formatted(file.filename(), file.filename()) : CLEAN, 100, 20, 120);
        }

        @Override
        public LlmCallResult verifyHighRisk(ReviewPolicySettings settings, ReviewTask task, PullRequestDiff diff,
            ReviewFindingResult candidate, LlmReviewContext context) {
            verifications++;
            assertThat(diff.files()).hasSize(3);
            return new LlmCallResult("""
                {"schemaVersion":"finding-verifier-v2","verdict":"VERIFIED","evidenceSupported":true,
                "preconditionsSatisfied":true,"addedLineValid":true,"protectionPresent":false,
                "existingProtection":"none","confidence":"HIGH","reason":"Argument is null"}
                """, 20, 10, 30);
        }
    }
}
