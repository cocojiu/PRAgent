package com.repoguard.agent.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.repoguard.agent.observability.LogContext;
import com.repoguard.agent.observability.RepoGuardMetrics;
import com.repoguard.agent.tenancy.TenantContext;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

class LlmChunkReviewAggregator {

    static final String CHUNK_PARTIAL_FAILURE_CATEGORY =
        LlmChunkReviewFallbackHandler.CHUNK_PARTIAL_FAILURE_CATEGORY;
    static final String BUDGET_EXHAUSTED_CATEGORY = LlmChunkReviewScheduler.BUDGET_EXHAUSTED_CATEGORY;
    static final String CHUNK_LIMIT_EXCEEDED_CATEGORY = LlmChunkReviewScheduler.CHUNK_LIMIT_EXCEEDED_CATEGORY;
    static final String EXECUTOR_REJECTED_CATEGORY = LlmChunkReviewScheduler.EXECUTOR_REJECTED_CATEGORY;

    private final LlmIncrementalReview reuse;
    private final LlmReviewQualityScorer qualityScorer;
    private final LlmChunkReviewScheduler chunkReviewScheduler;
    private final LlmChunkReviewFallbackHandler fallbackHandler;
    private final LlmChunkReviewResultAggregator resultAggregator;
    private final LlmHighRiskVerificationService verificationService;

    LlmChunkReviewAggregator(LlmReviewPromptBuilder promptBuilder, LlmRuleReviewMerger reviewMerger,
        LlmReviewQualityScorer qualityScorer, LlmReviewCostEstimator costEstimator, RepoGuardMetrics metrics,
        Executor chunkExecutor, int maxTotalChunks, int maxInFlightChunks
    ) {
        this(promptBuilder, reviewMerger, qualityScorer, costEstimator, metrics, chunkExecutor, maxTotalChunks,
            maxInFlightChunks, LlmHighRiskVerificationService.defaults(), new ReviewPipelineBudgetProperties());
    }

    LlmChunkReviewAggregator(LlmReviewPromptBuilder promptBuilder, LlmRuleReviewMerger reviewMerger,
        LlmReviewQualityScorer qualityScorer, LlmReviewCostEstimator costEstimator, RepoGuardMetrics metrics,
        Executor chunkExecutor, int maxTotalChunks, int maxInFlightChunks,
        LlmHighRiskVerificationService verificationService, ReviewPipelineBudgetProperties policy
    ) {
        this.reuse = policy.isIncrementalEnabled()
            ? new LlmIncrementalReview(promptBuilder, Ticker.systemTicker(), policy) : null;
        this.qualityScorer = Objects.requireNonNull(qualityScorer, "qualityScorer");
        this.verificationService = Objects.requireNonNull(verificationService, "verificationService");
        this.chunkReviewScheduler = new LlmChunkReviewScheduler(chunkExecutor, maxTotalChunks, maxInFlightChunks);
        this.fallbackHandler = new LlmChunkReviewFallbackHandler(metrics);
        this.resultAggregator = new LlmChunkReviewResultAggregator(promptBuilder, reviewMerger, costEstimator);
    }

    LlmHighRiskVerificationOutcome scoreAndVerify(ReviewPipelineContext context, PullRequestDiff slice,
        PullRequestDiff fullDiff, ReviewResult raw, ReviewBudget budget) {
        var scored = qualityScorer.score(raw, slice, context.promptContext());
        var verified = verificationService.verify(context, fullDiff, scored, budget);
        context.llmReviewCaller().recordCandidates(raw.findings() == null ? 0 : raw.findings().size(),
            scored.findings().size(), verified.review().findings().size());
        return verified;
    }

    ReviewResult aggregate(ReviewPipelineContext context, PullRequestDiff fullDiff, List<PullRequestDiffChunk> chunks,
                           LlmReviewResultParser reviewResultParser, ReviewBudget budget) {
        ReviewPolicySettings settings = context.settings();
        String traceId = LogContext.currentTraceId();
        var stats = new ReuseStats();
        List<ScoredChunk> scored = chunkReviewScheduler.schedule(chunks, budget,
            chunk -> reviewChunk(context, settings, chunk, reviewResultParser, traceId, budget, stats), this::fallback);
        List<LlmChunkReviewOutcome> outcomes = verifyChunks(context, fullDiff, scored, budget);
        return resultAggregator.aggregate(settings, fullDiff, chunks, outcomes, context.promptContext(),
            stats.summary());
    }

    private record ScoredChunk(LlmChunkReviewOutcome outcome, int parsedCount) {}

    private ScoredChunk fallback(PullRequestDiffChunk chunk, String category, RuntimeException failure) {
        return new ScoredChunk(fallbackHandler.fallback(chunk, category, failure), 0);
    }

    private List<LlmChunkReviewOutcome> verifyChunks(ReviewPipelineContext context, PullRequestDiff fullDiff,
                                                     List<ScoredChunk> scored, ReviewBudget budget) {
        var reviews = scored.stream().map(ScoredChunk::outcome)
            .filter(outcome -> outcome.callResult() != null).map(LlmChunkReviewOutcome::review).toList();
        if (reviews.isEmpty()) return scored.stream().map(ScoredChunk::outcome).toList();
        var verified = verificationService.verifyBatch(context, fullDiff, reviews, budget).iterator();
        var outcomes = new ArrayList<LlmChunkReviewOutcome>(scored.size());
        for (var chunk : scored) {
            var outcome = chunk.outcome();
            if (outcome.callResult() == null) {
                outcomes.add(outcome);
                continue;
            }
            var result = verified.next();
            context.llmReviewCaller().recordCandidates(chunk.parsedCount(), outcome.review().findings().size(),
                result.review().findings().size());
            outcomes.add(LlmChunkReviewOutcome.llm(result.review(),
                LlmCallResult.combine(outcome.callResult(), result.verificationUsage()), result.summary()));
        }
        return outcomes;
    }

    private ScoredChunk reviewChunk(ReviewPipelineContext context, ReviewPolicySettings settings,
        PullRequestDiffChunk chunk, LlmReviewResultParser reviewResultParser, String traceId,
        ReviewBudget budget, ReuseStats stats) {
        try (LogContext.Scope _ = LogContext.withReviewTask(context.task(), traceId)) {
            // A queued chunk may only reach a worker after its deadline.
            if (budget.exhausted()) {
                return fallback(chunk, BUDGET_EXHAUSTED_CATEGORY, null);
            }
            try {
                var caller = context.llmReviewCaller();
                Supplier<LlmCallResult> request = () -> caller.callChunk(
                    settings, context.task(), chunk, context.promptContext(), budget::remainingNanos);
                LlmCallResult callResult;
                ReviewResult raw;
                if (reuse == null) {
                    callResult = request.get();
                    raw = caller.parseReview(reviewResultParser, callResult.content());
                } else {
                    var initial = reuse.initial(context, chunk.diff(), reviewResultParser, request, stats, budget);
                    callResult = initial.callResult();
                    raw = initial.review();
                }
                var scored = qualityScorer.score(raw, chunk.diff(), context.promptContext());
                return new ScoredChunk(LlmChunkReviewOutcome.llm(scored, callResult),
                    raw.findings() == null ? 0 : raw.findings().size());
            } catch (RuntimeException ex) {
                if (ex instanceof LlmEvaluationBudget.BudgetExceededException) {
                    throw ex;
                }
                return fallback(chunk, fallbackHandler.category(ex), ex);
            }
        }
    }

    private static final class ReuseStats {
        private int hits, misses, sameHead, bypass;
        private long savedTokens;
        private java.math.BigDecimal savedCost = java.math.BigDecimal.ZERO;

        synchronized void hit(LlmCallResult avoided, ReviewPolicySettings settings) {
            hits++;
            savedTokens += (long) avoided.promptTokens() + avoided.completionTokens();
            var amount = new LlmReviewCostEstimator().snapshot(settings, avoided, false).estimatedAmount();
            savedCost = amount == null || savedCost == null ? null : savedCost.add(amount);
        }

        synchronized String summary() {
            if (hits + misses + sameHead + bypass == 0) return "";
            return "reuseV1=" + hits + "," + misses + "," + sameHead + "," + bypass + "," + savedTokens + ","
                + (savedCost == null ? "unknown" : savedCost.toPlainString()) + "; reusedChunks=" + hits + "; ";
        }
    }

    /** Candidate and numeric token counts only. Reprice avoided usage without charging it. */
    static final class LlmIncrementalReview {
        private final Cache<String, Entry> entries;
        private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LlmIncrementalReview.class);
        private final LlmReviewPromptBuilder prompts;

        private record Entry(String head, ReviewResult draft, LlmCallResult avoided) {}

        private final ReviewPipelineBudgetProperties policy;
        private final Cache<String, Flight> flights;
        private record Flight(String head, java.util.concurrent.CountDownLatch done) {}

        LlmIncrementalReview(LlmReviewPromptBuilder prompts, Ticker ticker, ReviewPipelineBudgetProperties policy) {
            this.policy = policy;
            this.prompts = prompts;
            flights = Caffeine.newBuilder().maximumSize(256).expireAfterWrite(Duration.ofSeconds(30))
                .ticker(ticker).build();
            entries = Caffeine.newBuilder().maximumSize(128).expireAfterWrite(Duration.ofMinutes(10))
                .ticker(ticker).recordStats()
                .evictionListener((key, value, cause) -> LOG.info("operation=incremental_eviction cause={}", cause))
                .build();
        }

        long evictions() {
            entries.cleanUp();
            return entries.stats().evictionCount();
        }

        LlmChunkReviewOutcome initial(ReviewPipelineContext context, PullRequestDiff slice,
                                     LlmReviewResultParser parser, Supplier<LlmCallResult> request) {
            return initial(context, slice, parser, request, new ReuseStats(), null);
        }

        private LlmChunkReviewOutcome initial(ReviewPipelineContext context, PullRequestDiff slice,
            LlmReviewResultParser parser, Supplier<LlmCallResult> request, ReuseStats stats, ReviewBudget budget) {
            var checkRelease = context.llmReviewCaller().incrementalReleaseCheck();
            String key = checkRelease == null || context.pending() == null ? null : key(context, slice);
            var mine = new Flight(slice.headSha(), new java.util.concurrent.CountDownLatch(1));
            Flight leader = key == null ? null : flights.asMap().putIfAbsent(key, mine);
            boolean owner = key != null && leader == null;
            boolean staged = false;
            try {
                Entry existing = key == null ? null : entries.getIfPresent(key);
                if (existing == null && leader != null && !leader.head().equals(slice.headSha())) {
                    // Wait for publication only. Never share the caller's raw result or its budget.
                    long wait = Math.min(1_000_000_000L, budget == null ? Long.MAX_VALUE : budget.remainingNanos() / 4);
                    try {
                        leader.done().await(wait, java.util.concurrent.TimeUnit.NANOSECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.util.concurrent.CancellationException("Incremental wait interrupted");
                    }
                    if ((budget != null && budget.exhausted()) || !policy.allows(TenantContext.currentTenantId(), slice))
                        throw new java.util.concurrent.CancellationException("Incremental deadline or permission expired");
                    existing = entries.getIfPresent(key);
                }
                if (existing != null && !existing.head().equals(slice.headSha())) {
                    checkRelease.accept(context.task());
                    stats.hit(existing.avoided(), context.settings());
                    return LlmChunkReviewOutcome.llm(existing.draft(),
                        new LlmCallResult("", 0, 0, 0, LlmStructuredOutputStatus.NOT_REQUESTED, 0, "INCREMENTAL_REUSE"));
                }
                synchronized (stats) {
                    if (key == null) stats.bypass++;
                    else if (existing == null) stats.misses++;
                    else stats.sameHead++;
                }
                LOG.info("operation=incremental_lookup result={} entries={} capacity=128",
                    key == null ? "bypass" : existing == null ? "miss" : "same_head", entries.estimatedSize());
                if (leader != null) LOG.info("operation=incremental_concurrent_load result=independent");
                LlmCallResult call = request.get();
                if (key == null || Thread.currentThread().isInterrupted() || call.content() == null
                    || call.content().length() > 65_536) {
                    return LlmChunkReviewOutcome.llm(context.llmReviewCaller().parseReview(parser, call.content()), call);
                }
                var input = new Input(slice);
                var review = parser.parse(call.content(), input);
                if (input.complete && !call.content().contains(slice.headSha().substring(0, 7))
                    && call.structuredOutputStatus() != LlmStructuredOutputStatus.FAILED
                    && call.structuredOutputStatus() != LlmStructuredOutputStatus.FALLBACK
                    && LlmUsageBudgetMath.complete(call)) {
                    var entry = new Entry(slice.headSha(), review, new LlmCallResult("", call.promptTokens(),
                        call.completionTokens(), call.totalTokens(), null, call.cachedInputTokens(), "AVOIDED"));
                    Long tenant = TenantContext.currentTenantId();
                    context.pending().stage(() -> {
                        try {
                            if (policy.allows(tenant, slice)) entries.put(key, entry);
                            else LOG.info("operation=incremental_publish result=revoked");
                        } finally {
                            if (owner) finish(key, mine);
                        }
                    });
                    staged = true;
                } else {
                    LOG.info("operation=incremental_publish result={}", !input.complete ? "incomplete"
                        : !LlmUsageBudgetMath.complete(call) ? "unknown_usage" : "unsafe_output");
                }
                return LlmChunkReviewOutcome.llm(review, call);
            } finally {
                if (owner && !staged) finish(key, mine);
            }
        }

        private void finish(String key, Flight flight) {
            flights.asMap().remove(key, flight);
            flight.done().countDown();
        }

        private static final class Input implements LlmReviewResultParser.InputObserver {
            private final PullRequestDiff slice;
            private boolean complete;

            Input(PullRequestDiff slice) { this.slice = slice; }

            @Override
            public void original(JsonNode root) {
                if (!LlmReviewVersions.SCHEMA.equals(root.path("schemaVersion").asText())) return;
                var findings = root.path("findings");
                if (!findings.isArray()) return;
                if (findings.isEmpty()) {
                    complete = "INFO".equals(root.path("riskLevel").asText());
                    return;
                }
                if (!LlmReviewSchemaRepairer.RISK_LEVELS.contains(root.path("riskLevel").asText())) return;
                var lines = LlmReviewQualityScorer.DiffLineIndex.from(slice).addedLinesByFile();
                for (var row : findings) {
                    var line = row.path("lineNumber");
                    var added = lines.get(row.path("filePath").asText());
                    if (added == null || !line.isIntegralNumber() || !line.canConvertToInt() || !added.containsKey(line.intValue())
                        || !LlmReviewSchemaRepairer.SEVERITY_LEVELS.contains(row.path("severity").asText())
                        || !LlmReviewSchemaRepairer.CONFIDENCE_LEVELS.contains(row.path("confidence").asText())
                        || !row.path("relatedFiles").isArray() || !row.path("relatedFiles").isEmpty()) return;
                    for (var field : List.of("severity", "message", "recommendation", "confidence", "evidence",
                        "issueType", "impact", "preconditions", "reviewDimension")) {
                        if (!row.path(field).isTextual() || row.path(field).asText().isBlank()) return;
                    }
                }
                complete = true;
            }

            @Override public void input(String shape, int raw, int discarded) {
                complete &= discarded == 0 && ("ARRAY".equals(shape) || "EMPTY".equals(shape));
            }
        }

        private String key(ReviewPipelineContext context, PullRequestDiff slice) {
            var task = context.task();
            var full = context.diff();
            var prompt = context.promptContext();
            Long tenant = TenantContext.currentTenantId();
            if (!policy.allows(tenant, slice) || task == null || !ReviewTaskSource.GITHUB_WEBHOOK.code().equals(task.getTriggerSource())
                || full == null || full.truncated() || slice.truncated() || slice.files().isEmpty()
                || prompt.budgetTruncated() || !prompt.limitations().isEmpty()
                || slice.headSha() == null || !slice.headSha().matches("[a-f0-9]{40}")
                || !slice.headSha().equals(task.getCommitSha()) || !slice.headSha().equals(full.headSha())
                || slice.owner() == null || slice.owner().isBlank() || !slice.owner().equals(task.getOrganization())
                || slice.repository() == null || slice.repository().isBlank() || !slice.repository().equals(task.getRepository())
                || slice.prNumber() == null || slice.prNumber() <= 0 || !slice.prNumber().equals(task.getPrNumber())
                || !slice.owner().equals(full.owner()) || !slice.repository().equals(full.repository())
                || !slice.prNumber().equals(full.prNumber())) return null;

            var classifier = new DiffRiskClassifier();
            if (slice.files().stream().anyMatch(file -> classifier.priority(file) < 4)) return null;
            var fingerprint = new Fingerprint();
            var settings = context.settings();
            fingerprint.add(tenant, slice.owner(), slice.repository(), slice.prNumber(), task.getBranchName(),
                task.getTitle(), task.getLlmReleaseKey(), settings.llmProvider(), settings.baseUrl(), settings.apiKey(),
                settings.modelName(), settings.generation(), settings.strategyRelease(), prompt.rulePolicyContext(),
                prompt.repositoryContextSummary(), prompts.systemPrompt());
            for (var file : slice.files()) {
                var source = file.context();
                if (file.patch() == null || file.patch().isBlank() || file.filename() == null
                    || source.status() != ChangedFileContext.Status.AVAILABLE || source.content().isBlank()
                    || !slice.headSha().equals(source.headSha()) || !file.filename().equals(source.filePath())) return null;
                fingerprint.add(file.filename(), file.status(), file.additions(), file.deletions(), file.patch(), sourceText(file));
            }
            // Normalize only the metadata field. Identical strings in titles, patches and evidence stay significant.
            var normalized = new PullRequestDiff(slice.owner(), slice.repository(), slice.prNumber(), "HEAD", slice.files());
            // Include related slices even when they fall beyond the rendering budget.
            var dependencies = new java.util.HashSet<String>();
            // Match outbound deduplication before rendering. Keep all non-identical dependencies.
            String rendered = prompt.distinctEvidence().renderFor(slice, related -> {
                dependencies.add(related.filePath());
                fingerprint.add(related.filePath(), related.role(), related.startLine(), related.endLine(), related.numberedContent());
            });
            for (var file : full.files()) {
                if (!dependencies.contains(file.filename())) continue;
                var source = file.context();
                if (!source.available() || !slice.headSha().equals(source.headSha())
                    || !file.filename().equals(source.filePath()) || source.content().isBlank()) return null;
                fingerprint.add(file.filename(), file.status(), file.patch(), sourceText(file));
            }
            fingerprint.add(rendered, prompts.buildPrompt(task, normalized, prompt));
            return fingerprint.finish();
        }

        // Java treats CRLF and LF as equivalent. Keep patches, rendered prompts and non-Java bytes exact.
        private static String sourceText(PullRequestChangedFile file) {
            String text = file.context().content();
            return file.filename().endsWith(".java") ? text.replace("\r\n", "\n") : text;
        }

        private static final class Fingerprint {
            private final MessageDigest hash;
            Fingerprint() {
                try {
                    hash = MessageDigest.getInstance("SHA-256");
                } catch (NoSuchAlgorithmException unavailable) {
                    throw new IllegalStateException(unavailable);
                }
            }
            void add(Object... fields) {
                for (Object field : fields) {
                    byte[] bytes = Objects.toString(field, "").getBytes(StandardCharsets.UTF_8);
                    hash.update(ByteBuffer.allocate(4).putInt(field == null ? -1 : bytes.length).array());
                    hash.update(bytes);
                }
            }
            String finish() { return HexFormat.of().formatHex(hash.digest()); }
        }
    }
}
