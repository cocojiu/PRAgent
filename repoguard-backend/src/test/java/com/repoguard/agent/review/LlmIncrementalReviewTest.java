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
import java.util.Set;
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
    private final ReviewPipelineBudgetProperties policy = policy(true);
    private final LlmIncrementalReview cache = new LlmIncrementalReview(prompts, clock::get, policy);

    private static ReviewPipelineBudgetProperties policy(boolean enabled) {
        var properties = new ReviewPipelineBudgetProperties();
        properties.setIncrementalEnabled(enabled);
        properties.setIncrementalRollout("7/Acme/Demo=100,8/acme/demo=100");
        return properties;
    }

    @Test
    void rolloutIsExplicitStableAndTenantScoped() {
        var properties = new ReviewPipelineBudgetProperties();
        var slice = context(FIRST).diff();
        properties.setIncrementalEnabled(true);
        assertThat(properties.allows(7L, slice)).isFalse();
        properties.setIncrementalRollout("7/acme/demo=25,8/acme/demo=0");
        assertThat(properties.allows(8L, slice)).isFalse();
        assertThat(properties.allows(9L, slice)).isFalse();
        assertThat(properties.allows(7L, new PullRequestDiff("acme", "other", 7, FIRST, slice.files()))).isFalse();
        assertThat(IntStream.rangeClosed(1, 100).filter(pr -> {
            boolean selected = properties.allows(7L, new PullRequestDiff("acme", "demo", pr, FIRST, slice.files()));
            assertThat(properties.allows(7L, new PullRequestDiff("ACME", "Demo", pr, NEXT, slice.files())))
                .isEqualTo(selected);
            return selected;
        }).count()).isEqualTo(25);
        for (String invalid : List.of("7/acme/demo=101", "acme/demo=10", "7/acme/demo=1,7/ACME/demo=2")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> properties.setIncrementalRollout(invalid))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void removingPermitBypassesWarmCacheAndStopsPublication(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
        throws java.io.IOException {
        try (var _ = TenantContext.withTenant(7L)) {
            var permit = dir.resolve("enabled");
            policy.setIncrementalPermitFile(permit);
            assertThat(reused(context(FIRST))).isFalse();
            java.nio.file.Files.createFile(permit);
            assertThat(reused(context(NEXT))).isFalse();
            assertThat(reused(context(FIRST))).isTrue();
            java.nio.file.Files.delete(permit);
            assertThat(reused(context(FIRST))).isFalse();
            java.nio.file.Files.createDirectory(permit);
            assertThat(reused(context(FIRST))).isFalse();
        }
    }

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
            assertThat(next.findings()).extracting(ReviewFindingResult::verificationStatus).containsOnly("VERIFIED");
            assertThat(next.riskLevel()).isEqualTo(baseline.riskLevel());
            assertThat(next.llmPromptSummary()).startsWith("reuseV1=1,2,0,0,120,").contains("reusedChunks=1");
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
            publish(first, new LlmCallResult("{\"findings\":[]}", 100, 20, 120));
            assertThat(reused(context(NEXT))).isFalse();
            var diff = diff(FIRST, List.of(file("A.java", FIRST, "read(null)")));
            var caller = new OfflineCaller(null);
            var call = caller.callLlm(first.settings(), first.task(), diff);
            String related = call.content().replace("[]", "[\"B.java\"]");
            publish(context(diff, first.settings(), first.promptContext()), new LlmCallResult(related, 100, 20, 120));
            var next = diff(NEXT, List.of(file("A.java", NEXT, "read(null)")));
            assertThat(reused(context(next, first.settings(), first.promptContext()))).isFalse();
        }
    }

    @Test
    void bypassesUnknownUsageAndStructuredFallback() {
        try (var _ = TenantContext.withTenant(7L)) {
            var first = context(FIRST);
            publish(first, new LlmCallResult(CLEAN, null, null, null));
            assertThat(reused(context(NEXT))).isFalse();
            clock.addAndGet(Duration.ofMinutes(11).toNanos());
            publish(first, new LlmCallResult(CLEAN, 100, 20, 120,
                LlmStructuredOutputStatus.FALLBACK));
            assertThat(reused(context(NEXT))).isFalse();
        }
    }

    @Test
    void expiryCountsEvictionAndRequiresAnotherFullReview() {
        try (var _ = TenantContext.withTenant(7L)) {
            assertThat(reused(context(FIRST))).isFalse();
            assertThat(reused(context(NEXT))).isTrue();
            assertThat(cache.evictions()).isZero();
            clock.addAndGet(Duration.ofMinutes(11).toNanos());
            assertThat(cache.evictions()).isOne();
            assertThat(reused(context(NEXT))).isFalse();
        }
    }

    @Test
    void bypassesSensitivePathsAndReusesOnlyEquivalentJavaLineEndings() {
        try (var _ = TenantContext.withTenant(7L)) {
            for (String path : List.of("Auth.java", "db/migration/V1.sql", "config.json", ".github/checks/a.java",
                    "sample.txt", "Plain.java")) {
                var first = diff(FIRST, List.of(file(path, FIRST, "read(value);\r\nreturn;")));
                var next = diff(NEXT, List.of(file(path, NEXT, "read(value);\nreturn;")));
                var settings = LlmUsageBudgetMathTest.settings();
                assertThat(reused(context(first, settings, LlmReviewContext.legacy()))).isFalse();
                assertThat(reused(context(next, settings, LlmReviewContext.legacy()))).as(path)
                    .isEqualTo(path.equals("Plain.java"));
                if (!path.equals("Plain.java")) {
                    var repeat = diff(FIRST, List.of(file(path, FIRST, "read(value);\nreturn;")));
                    assertThat(reused(context(repeat, settings, LlmReviewContext.legacy()))).as(path)
                        .isEqualTo(path.equals("sample.txt"));
                }
            }
        }
    }

    @Test
    void identicalDuplicateSlicesMatchOutboundDeduplicationButDifferentEvidenceInvalidatesReuse() {
        try (var _ = TenantContext.withTenant(7L)) {
            var settings = LlmUsageBudgetMathTest.settings();
            var first = diff(FIRST, List.of(file("Plain.java", FIRST, "read(value);")));
            var next = diff(NEXT, List.of(file("Plain.java", NEXT, "read(value);")));
            var source = new LlmContextSlice("Plain.java", 1, 1, LlmContextSlice.Role.SOURCE,
                "1 read(value);", Set.of(), 1);
            var other = new LlmContextSlice("Plain.java", 1, 1, LlmContextSlice.Role.SOURCE,
                "1 read(other);", Set.of(), 1);
            var single = new LlmReviewContext(List.of(source), "", List.of(), false, 24000, 8);
            var duplicate = new LlmReviewContext(List.of(source, source), "", List.of(), false, 24000, 8);
            var changed = new LlmReviewContext(List.of(source, other), "", List.of(), false, 24000, 8);
            assertThat(prompts.buildPrompt(null, first, duplicate)).isEqualTo(prompts.buildPrompt(null, first, single));
            assertThat(reused(context(first, settings, duplicate))).isFalse();
            assertThat(reused(context(next, settings, single))).isTrue();
            assertThat(reused(context(next, settings, changed))).isFalse();
        }
    }

    @Test
    void keepsFullSensitiveContextAndPreservesChangedLinesForOrdinaryFiles() {
        var slicer = new LlmSourceContextSlicer(new com.repoguard.agent.config.LlmReviewContextProperties());
        String source = "int ordinaryValue = 1;\n".repeat(180);
        var changed = file("Plain.java", FIRST, source);
        var ordinary = slicer.slice(changed, 4);
        assertThat(ordinary.startLine()).isOne();
        assertThat(ordinary.endLine()).isEqualTo(41);
        assertThat(slicer.slice(changed, 1).endLine()).isEqualTo(180);
    }

    private static ReviewResult completed() {
        return ReviewResult.completed("INFO", List.of(), null, null, null, "parsed", "complete");
    }

    private boolean reused(ReviewPipelineContext context) {
        return publish(context, new LlmCallResult(CLEAN, 100, 20, 120));
    }

    private boolean publish(ReviewPipelineContext context, LlmCallResult call) {
        var pending = new PullRequestReviewer.PendingReuse();
        var result = pending.collect(() -> initial(context, context.diff(), call));
        pending.persisted(completed());
        return result;
    }

    private boolean initial(ReviewPipelineContext context, PullRequestDiff slice, LlmCallResult call) {
        var captured = new ReviewPipelineContext(context.task(), context.diff(), context.settings(), "summary",
            System.nanoTime(), context.llmReviewCaller(), context.promptContext());
        var result = cache.initial(captured, slice, parser, () -> call);
        return "INCREMENTAL_REUSE".equals(result.callResult().usageSource());
    }

    @Test
    void concurrentHeadsWaitForPersistenceAndChargeOnlyTheLeader() throws Exception {
        var start = new java.util.concurrent.CountDownLatch(9);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var _ = TenantContext.withTenant(7L);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var leader = new PullRequestReviewer.PendingReuse();
            var futures = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            leader.collect(() -> {
                var first = context(FIRST);
                return cache.initial(first, first.diff(), parser, () -> {
                    calls.incrementAndGet();
                    for (int i = 0; i < 9; i++) {
                        futures.add(executor.submit(() -> {
                            try (var _ = TenantContext.withTenant(7L)) {
                                return new PullRequestReviewer.PendingReuse().collect(() -> {
                                    var next = context(NEXT);
                                    start.countDown();
                                    return cache.initial(next, next.diff(), parser, () -> {
                                        calls.incrementAndGet();
                                        return new LlmCallResult(CLEAN, 100, 20, 120);
                                    }).callResult().usageSource();
                                });
                            }
                        }));
                    }
                    return new LlmCallResult(CLEAN, 100, 20, 120);
                });
            });
            assertThat(start.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(futures).noneMatch(java.util.concurrent.Future::isDone);
            leader.persisted(completed());
            for (var result : futures) {
                assertThat(result.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("INCREMENTAL_REUSE");
            }
            assertThat(calls.get()).isOne();
        }
    }

    @Test
    void failedOrIncompleteAttemptCannotPublishCandidates() {
        try (var _ = TenantContext.withTenant(7L)) {
            var first = context(FIRST);
            var call = new LlmCallResult(CLEAN, 100, 20, 120);
            var pending = new PullRequestReviewer.PendingReuse();
            pending.collect(() -> initial(first, first.diff(), call));
            var next = context(NEXT);
            var probe = new PullRequestReviewer.PendingReuse();
            assertThat(probe.collect(() -> initial(next, next.diff(), call))).isFalse();
            pending.persisted(ReviewResult.fallback("INFO", "failed", List.of()));
            assertThat(reused(next)).isFalse();
        }
    }

    @Test
    void rejectsBadLineAndUnknownSeverityOrConfidence() {
        try (var _ = TenantContext.withTenant(7L)) {
            var before = context(FIRST);
            var diff = diff(FIRST, List.of(file("A.java", FIRST, "read(null)")));
            var raw = new OfflineCaller(null).callLlm(before.settings(), before.task(), diff).content();
            for (String invalid : List.of(raw.replace("\"lineNumber\":1", "\"lineNumber\":2"),
                raw.replace("\"severity\":\"HIGH\"", "\"severity\":\"OTHER\""),
                raw.replace("\"confidence\":\"HIGH\"", "\"confidence\":\"UNKNOWN\""))) {
                assertThat(invalid).isNotEqualTo(raw);
                publish(context(diff, before.settings(), before.promptContext()), new LlmCallResult(invalid, 100, 20, 120));
                var next = diff(NEXT, List.of(file("A.java", NEXT, "read(null)")));
                assertThat(reused(context(next, before.settings(), before.promptContext()))).isFalse();
                clock.addAndGet(Duration.ofMinutes(11).toNanos());
            }
        }
    }

    @Test
    void invalidatesOnHiddenDependencyChangeBeyondRelatedFileLimit() {
        try (var _ = TenantContext.withTenant(7L)) {
            assertThat(dependent(FIRST, "mode=allow")).isFalse();
            assertThat(dependent(NEXT, "mode=allow")).isTrue();
            assertThat(dependent(NEXT, "mode=deny")).isFalse();
        }
    }

    private boolean dependent(String head, String config) {
        var a = file("A.java", head, "read(value)");
        var full = diff(head, List.of(a, file("settings", head, config)));
        var related = new LlmContextSlice("settings", 1, 1, LlmContextSlice.Role.CONFIG,
            "unchanged slice", java.util.Set.of(), 1);
        var prompt = new LlmReviewContext(List.of(related), "", List.of(), false, 24000, 0);
        var current = context(full, LlmUsageBudgetMathTest.settings(), prompt);
        var pending = new PullRequestReviewer.PendingReuse();
        boolean reused = pending.collect(() -> initial(current, diff(head, List.of(a)), new LlmCallResult(CLEAN, 100, 20, 120)));
        pending.persisted(completed());
        return reused;
    }

    @Test
    void partialAndUnboundReviewsNeverSeedOrReadTheCache() {
        try (var _ = TenantContext.withTenant(7L)) {
            var first = context(FIRST);
            var next = context(NEXT);
            var call = new LlmCallResult(CLEAN, 100, 20, 120);
            assertThat(initial(first, first.diff(), call)).isFalse();
            var partial = new PullRequestReviewer.PendingReuse();
            assertThat(partial.collect(() -> initial(first, first.diff(), call))).isFalse();
            partial.persisted(completed().withIncompleteInput("budget", "truncated"));
            assertThat(reused(next)).isFalse();
            assertThat(initial(first, first.diff(), call)).isFalse();
            assertThat(reused(first)).isTrue();
        }
    }

    @Test
    void concurrentStagesPublishOnceAndLateWorkersAreIgnored() {
        var pending = new PullRequestReviewer.PendingReuse();
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        pending.collect(() -> {
            IntStream.range(0, 64).parallel().forEach(i -> pending.stage(writes::incrementAndGet));
            return true;
        });
        pending.stage(writes::incrementAndGet);
        assertThat(writes.get()).isZero();
        pending.persisted(completed());
        pending.persisted(completed());
        assertThat(writes.get()).isEqualTo(64);
    }

    private ReviewResult replay(OfflineCaller caller, String head, String b, String c) {
        var full = diff(head, List.of(file("A.java", head, "read(null)"), file("B.java", head, b),
            file("C.java", head, c)));
        var chunks = IntStream.range(0, 3).mapToObj(i -> new PullRequestDiffChunk(i + 1, 3,
            diff(head, List.of(full.files().get(i))), 1, 1, 0, List.of())).toList();
        var pending = new PullRequestReviewer.PendingReuse();
        var result = pending.collect(() -> {
            var context = new ReviewPipelineContext(task(head), full, LlmUsageBudgetMathTest.settings(), "summary",
                System.nanoTime(), caller, prompts.buildContext(full));
            return caller.aggregator.aggregate(context, full, chunks, parser,
                ReviewBudget.startingAt(System.nanoTime(), Duration.ofSeconds(30)));
        });
        pending.persisted(completed());
        return result;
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
                Runnable::run, 64, 2, new LlmHighRiskVerificationService(
                new com.repoguard.agent.config.LlmVerificationProperties(),
                new LlmHighRiskVerificationParser(mapper, new LlmReviewJsonExtractor()),
                new FindingPolicyResolver(), new ServerRiskAggregator()), policy(cache != null));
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
