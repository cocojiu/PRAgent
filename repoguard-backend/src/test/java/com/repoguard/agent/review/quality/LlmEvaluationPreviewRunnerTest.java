package com.repoguard.agent.review.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.repoguard.agent.review.LlmParseStatus;
import com.repoguard.agent.review.LlmPullRequestReviewer;
import com.repoguard.agent.review.PullRequestDiff;
import com.repoguard.agent.review.ReviewDeadline;
import com.repoguard.agent.review.ReviewFindingResult;
import com.repoguard.agent.review.ReviewResult;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class LlmEvaluationPreviewRunnerTest {

    @Test
    void identifiesChunkFilesByOriginalPositionOnly() {
        var a = new com.repoguard.agent.review.PullRequestChangedFile("a", "modified", 1, 0, "+a");
        var b = new com.repoguard.agent.review.PullRequestChangedFile("b", "modified", 1, 0, "+b");
        var original = new com.repoguard.agent.review.PullRequestDiff("o", "r", 1, "h", List.of(a, b));
        var chunk = new com.repoguard.agent.review.PullRequestDiff("o", "r", 1, "h", List.of(b, b));
        assertThat(LlmEvaluationPreviewRunner.fileOrdinals(original, chunk)).containsExactly(2);
        assertThat(LlmEvaluationPreviewRunner.fileOrdinals(original, null)).isEmpty();
    }

    @Test
    void keepsRawPredictionsAndSeparatesRejectedCandidatesBeforeDisplayLimit() {
        var reviewer = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        var runner = new LlmEvaluationPreviewRunner(reviewer);
        var rejected = new ReviewFindingResult("MEDIUM", "LLM", null, "src/App.java", null,
            "message", "fix", "MEDIUM", "", "", "", false, "DATA", "OBSERVE",
            "llm_candidate_precheck_rejected:not_changed_line:42", "TYPE", "", List.of(), false, "PRECHECK_REJECTED");
        var rows = new java.util.ArrayList<>(java.util.Collections.nCopies(11, rejected));
        rows.set(1, new ReviewFindingResult("LOW", "LLM", null, "src/App.java", null, "message", "fix"));
        rows.set(2, new ReviewFindingResult("MEDIUM", "LLM", null, "src/App.java", 2,
            "message", "fix", "MEDIUM", "", "", "", false, "DATA", "OBSERVE",
            "llm_candidate_precheck_rejected:schema_incomplete", "TYPE", "", List.of(), false, "PRECHECK_REJECTED"));
        rows.set(3, new ReviewFindingResult("LOW", "LLM", null, "src/App.java", 2,
            "message", "fix", "MEDIUM", "", "", "", false, "DATA", "OBSERVE",
            "llm_candidate_precheck_rejected:weak_anchor", "TYPE", "", List.of(), false, "PRECHECK_REJECTED"));
        var initial = LlmEvaluationDiagnostics.initialize(List.of("case-1"), "review-prompt-v5", false);
        for (boolean includeRule : List.of(false, true)) {
            if (includeRule) rows.add(new ReviewFindingResult("LOW", "RULE", "R", "src/App.java", 2, "m", "f"));
            var result = ReviewResult.completed("HIGH", rows, "openai", "gpt-test", 120, LlmParseStatus.PARSED.code(),
                "summary", 10, 20, 30, BigDecimal.ONE);
            when(reviewer.reviewForEvaluation(any(), any(), any(), eq("openai"), eq("gpt-test"))).thenReturn(result);
            var trace = new LlmEvaluationDiagnostics.Trace();
            trace.input("ARRAY", 14, 2);
            trace.input("SINGLE", 1, 0);
            trace.input("EMPTY", 0, 0);
            for (int i = 0; i < 12; i++) trace.removed(sample(false, null), rows.get(2), true, false, true, true, false);
            trace.count(8, 7, 7);
            trace.count(5, 4, 4);
            var observation = runner.run(sample(false, null), "openai", "gpt-test", ReviewDeadline.unlimited(), null, trace);
            var row = LlmEvaluationDiagnostics.update(initial, "case-1", "SUCCEEDED", null, observation, trace)
                .samples().getFirst();
            assertThat(row.removedCandidates()).hasSize(10);
            var removal = row.removedCandidates().getFirst();
            assertThat(removal.fileOrdinal()).isOne();
            assertThat(removal.lineNumber()).isEqualTo(2);
            assertThat(removal.evidenceSupported()).isFalse();
            assertThat(removal.toString()).doesNotContain("src/App.java", "message", "fix");
            assertThat(row.inputCounts().raw()).isEqualTo(15);
            assertThat(row.inputCounts().emptyArrays()).isOne();
            assertThat(row.inputCounts().discarded()).isEqualTo(2);
            assertThat(row.inputCounts().singleObjects()).isOne();
            assertThat(row.candidateCounts().parsed()).isEqualTo(13);
            assertThat(row.candidateCounts().scored()).isEqualTo(11);
            assertThat(row.candidateCounts().afterVerification()).isEqualTo(11);
            assertThat(row.predictedFinding()).isTrue();
            assertThat(row.retainedFinding()).isEqualTo(includeRule);
            assertThat(row.modelLocationHit()).isNull();
            var positive = new LlmEvaluationDiagnostics.Trace();
            var observed = runner.run(sample(true, "src/App.java:2"), "openai", "gpt-test",
                ReviewDeadline.unlimited(), null, positive);
            var labeled = LlmEvaluationDiagnostics.update(initial, "case-1", "SUCCEEDED", null, observed, positive)
                .samples().getFirst();
            assertThat(labeled.ruleLocationHit()).isEqualTo(includeRule);
            assertThat(labeled.modelLocationHit()).isFalse();
            assertThat(row.excludedModelCount()).isEqualTo(11);
            assertThat(row.findingSignals()).hasSize(10);
            var signal = row.findingSignals().getFirst();
            assertThat(signal.anchorReason()).isEqualTo("not_changed_line");
            assertThat(signal.reportedLine()).isEqualTo(42);
            assertThat(signal.lineNumber()).isNull();
            assertThat(row.findingSignals().get(2).anchorReason()).isEqualTo("schema_incomplete");
            assertThat(row.findingSignals().get(3).anchorReason()).isEqualTo("weak_anchor");
            assertThat(row.findingSignals().get(3).lineNumber()).isEqualTo(2);
            assertThat(row.findingSignals().get(2).lineNumber()).isEqualTo(2);
        }
    }

    @Test
    void creditsModelAloneWhenItLocatesTheLabeledCatch() {
        var reviewer = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        var sample = sample(true, "src/App.java:38");
        var finding = new ReviewFindingResult("MEDIUM", "LLM", "CATCH", "src/App.java", 38, "Broad catch", "Limit scope");
        var result = ReviewResult.completed("MEDIUM", List.of(finding), "openai", "gpt-test", 120,
            LlmParseStatus.PARSED.code(), "summary", 10, 20, 30, BigDecimal.ONE);
        when(reviewer.reviewForEvaluation(any(), any(), any(), eq("openai"), eq("gpt-test"))).thenReturn(result);
        var trace = new LlmEvaluationDiagnostics.Trace();
        var observed = new LlmEvaluationPreviewRunner(reviewer).run(sample, "openai", "gpt-test",
            ReviewDeadline.unlimited(), null, trace);
        var initial = LlmEvaluationDiagnostics.initialize(List.of("case-1"), "review-prompt-v5", false);
        var row = LlmEvaluationDiagnostics.update(initial, "case-1", "SUCCEEDED", null, observed, trace).samples().getFirst();
        assertThat(row.modelLocationHit()).isTrue();
        assertThat(row.ruleLocationHit()).isFalse();
        assertThat(row.retainedFinding()).isTrue();
    }

    @Test
    void reducesProductionReviewToAggregateLabelsWithoutReturningPayload() {
        LlmPullRequestReviewer reviewer = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        LlmEvaluationPreviewRunner runner = new LlmEvaluationPreviewRunner(reviewer);
        LlmEvaluationDatasetLoader.EvaluationCase sample = sample(true, "src/App.java:2");
        ReviewResult result = ReviewResult.completed(
            "HIGH",
            List.of(
                new ReviewFindingResult("HIGH", "LLM", "RG-LLM-1", "src/App.java", 2, "message", "fix"),
                new ReviewFindingResult("LOW", "RULE", "RG-RULE-1", "src/Other.java", 3, "message", "fix")
            ),
            "openai", "gpt-test", 120, LlmParseStatus.PARSED.code(), "summary", 10, 20, 30,
            BigDecimal.valueOf(0.01)
        );
        when(reviewer.reviewForEvaluation(any(), any(), any(), eq("openai"), eq("gpt-test")))
            .thenReturn(result);

        LlmEvaluationObservation observation = runner.run(sample, "openai", "gpt-test", ReviewDeadline.unlimited());

        assertThat(observation.expectedFinding()).isTrue();
        assertThat(observation.predictedFinding()).isTrue();
        assertThat(observation.predictedSeverity()).isEqualTo("HIGH");
        assertThat(observation.anchorValid()).isTrue();
        assertThat(observation.predictionKey()).hasSize(64);
        assertThat(observation.parseSucceeded()).isTrue();
        assertThat(observation.latencyMs()).isEqualTo(120);
        assertThat(observation.totalTokens()).isEqualTo(30);
        assertThat(observation.estimatedCost()).isEqualByComparingTo("0.01");
        assertThat(observation.ruleFindingCount()).isEqualTo(1);
        assertThat(observation.llmFindingCount()).isEqualTo(1);
        assertThat(observation.sampleContext().changedLineCount()).isEqualTo(5);
        assertThat(observation.sampleContext().expectedLocationKey()).hasSize(64);
        assertThat(observation.split()).isEqualTo(LlmEvaluationObservation.EvaluationSplit.FIXED_REGRESSION);
        verify(reviewer).reviewForEvaluation(any(), any(), any(), eq("openai"), eq("gpt-test"));
    }

    @Test
    void handlesNoFindingsFallbackAndUnknownSplit() {
        LlmPullRequestReviewer reviewer = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        LlmEvaluationPreviewRunner runner = new LlmEvaluationPreviewRunner(reviewer);
        LlmEvaluationDatasetLoader.EvaluationCase sample = sample(false, null);
        sample = new LlmEvaluationDatasetLoader.EvaluationCase(
            sample.caseId(), sample.sourceRepositoryKey(), "not-a-split", sample.language(), sample.fileTypeGroup(),
            sample.expectedLocationKey(), sample.expectedFinding(), sample.expectedSeverity(), sample.organization(),
            sample.repository(), sample.prNumber(), sample.headSha(), sample.title(), sample.branch(), sample.files(),
            null, null, null, Boolean.TRUE
        );
        when(reviewer.reviewForEvaluation(any(), any(), any(), eq("openai"), eq("gpt-test")))
            .thenReturn(ReviewResult.fallback("INFO", "unavailable", List.of()));

        LlmEvaluationObservation observation = runner.run(sample, "openai", "gpt-test", ReviewDeadline.unlimited());

        assertThat(observation.predictedFinding()).isFalse();
        assertThat(observation.predictedSeverity()).isEqualTo("NONE");
        assertThat(observation.anchorValid()).isTrue();
        assertThat(observation.predictionKey()).isEmpty();
        assertThat(observation.parseSucceeded()).isFalse();
        assertThat(observation.parseFailed()).isFalse();
        assertThat(observation.transportFailed()).isTrue();
        assertThat(observation.failureCategories()).isEqualTo("llm_fallback");
        assertThat(observation.estimatedCost()).isZero();
        assertThat(observation.commentPublishAttempted()).isTrue();
        assertThat(observation.commentIgnored()).isTrue();
        assertThat(observation.split()).isEqualTo(LlmEvaluationObservation.EvaluationSplit.UNSPECIFIED);
    }

    @Test
    void diagnosticFindingsAreBoundedAndContainNoFreeText() {
        var reviewer = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        var runner = new LlmEvaluationPreviewRunner(reviewer);
        var finding = new ReviewFindingResult("HIGH", "LLM", "secret-rule", "src/App.java", 2, "secret-message", "secret-fix");
        var unknown = new ReviewFindingResult("secret-level", "secret-source", "private", "private.txt", -1, "text", "fix");
        var rows = new java.util.ArrayList<>(java.util.Collections.nCopies(12, finding));
        rows.set(1, unknown);
        var result = ReviewResult.completed("HIGH", rows, "openai", "gpt-test", 120, LlmParseStatus.PARSED.code(),
            "secret-summary", 10, 20, 30, BigDecimal.ONE);
        when(reviewer.reviewForEvaluation(any(), any(), any(), eq("openai"), eq("gpt-test"))).thenReturn(result);
        var trace = new LlmEvaluationDiagnostics.Trace();
        var observation = runner.run(sample(false, null), "openai", "gpt-test", ReviewDeadline.unlimited(), null, trace);
        var initial = LlmEvaluationDiagnostics.initialize(List.of("case-1"), "review-prompt-v5", false);
        var updated = LlmEvaluationDiagnostics.update(initial, "case-1", "SUCCEEDED", null, observation, trace);
        var signals = updated.samples().getFirst().findingSignals();
        assertThat(signals).hasSize(10);
        assertThat(signals.getFirst().fileOrdinal()).isEqualTo(1);
        assertThat(signals.getFirst().lineNumber()).isEqualTo(2);
        assertThat(signals.getFirst().source()).isEqualTo("LLM");
        assertThat(signals.get(1).source()).isEqualTo("UNKNOWN");
        assertThat(signals.get(1).fileOrdinal()).isNull();
        assertThat(signals.get(1).lineNumber()).isNull();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var json = LlmEvaluationDiagnostics.encode(mapper, updated);
        assertThat(json).doesNotContain("secret-", "private", "App.java", "patch");
        assertThat(LlmEvaluationDiagnostics.decode(mapper, json)).isEqualTo(updated);
        assertThat(LlmEvaluationDiagnostics.update(initial, "case-1", "FAILED", "PARSE_FAILED", observation, trace)
            .samples().getFirst().findingSignals()).isNull();
    }

    @Test
    void rejectsExpiredReviewDeadlineBeforeCallingReviewer() {
        LlmPullRequestReviewer reviewer = org.mockito.Mockito.mock(LlmPullRequestReviewer.class);
        LlmEvaluationPreviewRunner runner = new LlmEvaluationPreviewRunner(reviewer);

        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> runner.run(
            sample(false, null), "openai", "gpt-test", ReviewDeadline.startingAt(0, java.time.Duration.ofNanos(1), () -> 2)
        ))).isInstanceOf(RuntimeException.class);
        org.mockito.Mockito.verifyNoInteractions(reviewer);
    }

    private LlmEvaluationDatasetLoader.EvaluationCase sample(boolean expectedFinding, String location) {
        return new LlmEvaluationDatasetLoader.EvaluationCase(
            "case-1", "repo-1", "FIXED_REGRESSION", "java", "jvm", location, expectedFinding,
            expectedFinding ? "HIGH" : "NONE", "org", "repo", 1, "head", "title", "main",
            List.of(new LlmEvaluationDatasetLoader.EvaluationFile("src/App.java", "modified", 3, 2, "patch")),
            Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.FALSE
        );
    }
}
