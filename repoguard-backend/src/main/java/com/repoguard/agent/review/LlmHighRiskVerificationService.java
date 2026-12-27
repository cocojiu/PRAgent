package com.repoguard.agent.review;

import com.repoguard.agent.config.LlmVerificationProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class LlmHighRiskVerificationService {

    private static final Logger LOGGER = LoggerFactory.getLogger(LlmHighRiskVerificationService.class);

    private final LlmVerificationProperties properties;
    private final Function<String, LlmHighRiskVerificationDecision> parser;
    private final FindingPolicyResolver policyResolver;
    private final ServerRiskAggregator riskAggregator;

    @Autowired
    LlmHighRiskVerificationService(
        LlmVerificationProperties properties,
        LlmHighRiskVerificationParser parser,
        FindingPolicyResolver policyResolver,
        ServerRiskAggregator riskAggregator
    ) {
        this(properties, Objects.requireNonNull(parser, "parser")::parse, policyResolver, riskAggregator);
    }

    private LlmHighRiskVerificationService(
        LlmVerificationProperties properties,
        Function<String, LlmHighRiskVerificationDecision> parser,
        FindingPolicyResolver policyResolver,
        ServerRiskAggregator riskAggregator
    ) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.parser = Objects.requireNonNull(parser, "parser");
        this.policyResolver = Objects.requireNonNull(policyResolver, "policyResolver");
        this.riskAggregator = Objects.requireNonNull(riskAggregator, "riskAggregator");
    }

    static LlmHighRiskVerificationService defaults() {
        return new LlmHighRiskVerificationService(
            new LlmVerificationProperties(),
            content -> {
                throw new IllegalStateException("Configured high-risk verification parser is unavailable");
            },
            new FindingPolicyResolver(),
            new ServerRiskAggregator()
        );
    }

    LlmHighRiskVerificationOutcome verify(
        ReviewPipelineContext context,
        PullRequestDiff diff,
        ReviewResult scoredReview,
        ReviewBudget budget
    ) {
        return verifyBatch(context, diff, Collections.singletonList(scoredReview), budget).getFirst();
    }

    List<LlmHighRiskVerificationOutcome> verifyBatch(
        ReviewPipelineContext context, PullRequestDiff diff, List<ReviewResult> reviews, ReviewBudget budget
    ) {
        var slices = reviews.stream().map(Slice::new).toList();
        var candidates = new ArrayList<Candidate>();
        var ranker = new RiskLevelRanker();
        for (var slice : slices) {
            for (int i = 0; i < slice.resolved.size(); i++) {
                var finding = slice.resolved.get(i);
                if (LlmVerificationStatus.PENDING.name().equalsIgnoreCase(finding.verificationStatus())) {
                    candidates.add(new Candidate(slice, i, ranker.rank(finding.severity())));
                }
            }
        }
        // Stable sort preserves input chunk and finding order for ties, regardless of worker completion.
        candidates.sort(Comparator.comparingInt(Candidate::rank).reversed());
        for (var candidate : candidates) {
            verifyCandidate(context, diff, budget, candidate.slice(), candidate.index());
        }
        return slices.stream().map(slice -> slice.finish(riskAggregator)).toList();
    }

    private record Candidate(Slice slice, int index, int rank) {}

    private static final class Slice {
        private final List<ReviewFindingResult> resolved;
        private LlmCallResult usage;
        private int attempted;
        private int verified;
        private int rejected;
        private int unavailable;
        private boolean partialUsage;

        Slice(ReviewResult review) {
            resolved = new ArrayList<>(review == null || review.findings() == null ? List.of() : review.findings());
        }

        LlmHighRiskVerificationOutcome finish(ServerRiskAggregator risk) {
            var retained = resolved.stream().filter(Objects::nonNull).toList();
            return new LlmHighRiskVerificationOutcome(
                ReviewResult.completed(risk.aggregate(retained), retained), usage,
                new LlmVerificationSummary(attempted, verified, rejected, unavailable, partialUsage)
            );
        }
    }

    private void verifyCandidate(ReviewPipelineContext context, PullRequestDiff diff, ReviewBudget budget,
                                 Slice slice, int index) {
        var finding = slice.resolved.get(index);
        String unavailableReason = !properties.isEnabled() ? "verification_disabled"
            : budget.exhausted() ? "pipeline_budget_exhausted"
            : !context.llmReviewCaller().supportsHighRiskVerification() ? "caller_does_not_support_verification"
            : !budget.reserveVerification(properties.getMaxCandidates()) ? "max_candidates" : null;
        if (unavailableReason != null) {
            var status = "max_candidates".equals(unavailableReason)
                ? LlmVerificationStatus.LIMIT_EXCEEDED : LlmVerificationStatus.UNAVAILABLE;
            slice.resolved.set(index, policyResolver.downgradeLlmCandidate(finding, status, unavailableReason));
            slice.unavailable++;
            return;
        }
        slice.attempted++;
        LlmCallResult callResult = null;
        try {
            callResult = context.llmReviewCaller().verifyHighRisk(
                context.settings(), context.task(), diff, finding, context.promptContext(), budget::remainingNanos
            );
            if (callResult == null) {
                throw new IllegalStateException("High-risk verification returned no response");
            }
            slice.partialUsage |= !LlmUsageBudgetMath.complete(callResult);
            slice.usage = LlmCallResult.combine(slice.usage, callResult);
            LlmHighRiskVerificationDecision decision = parser.apply(callResult.content());
            if (decision.verified() || decision.verdict() == LlmHighRiskVerificationDecision.Verdict.UNCERTAIN) {
                slice.resolved.set(index, policyResolver.resolveVerifiedLlmCandidate(
                    finding, decision, effectiveEnforcementMode(context.settings())
                ));
            } else {
                slice.resolved.set(index, null);
                try {
                    context.llmReviewCaller().removed(finding, decision);
                } catch (RuntimeException ignored) {
                    LOGGER.warn("Verification removal metadata unavailable");
                }
            }
            if (decision.verified()) {
                slice.verified++;
            } else {
                slice.rejected++;
            }
        } catch (RuntimeException ex) {
            if (ex instanceof LlmEvaluationBudget.BudgetExceededException) {
                throw ex;
            }
            // A malformed decision can still carry valid usage. Admission denial never sent a request.
            if (callResult == null && !(ex instanceof LlmUsageBudgetLedger.AdmissionDeniedException)) {
                slice.partialUsage = true;
            }
            LOGGER.warn(
                "LLM high-risk verification unavailable operation=llm_high_risk_verification "
                    + "result=degraded file={} line={} exceptionType={}",
                finding.filePath(),
                finding.lineNumber(),
                ex.getClass().getName()
            );
            slice.resolved.set(index, policyResolver.downgradeLlmCandidate(
                finding,
                LlmVerificationStatus.UNAVAILABLE,
                ex.getClass().getSimpleName()
            ));
            slice.unavailable++;
        }
    }

    private EnforcementMode effectiveEnforcementMode(ReviewPolicySettings settings) {
        EnforcementMode configured = properties.enforcementMode();
        if (settings == null || settings.strategyRelease() == null) {
            return configured;
        }
        ReviewStrategyRelease release = settings.strategyRelease();
        if (!release.replayVerified() || !release.supportsRuntimeVersions()) {
            return EnforcementMode.OBSERVE;
        }
        return rank(release.enforcementMode()) <= rank(configured)
            ? release.enforcementMode()
            : configured;
    }

    private int rank(EnforcementMode mode) {
        return switch (mode) {
            case OBSERVE -> 1;
            case COMMENT -> 2;
            case BLOCK -> 3;
        };
    }
}
