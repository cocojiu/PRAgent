package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.repoguard.agent.review.PullRequestChangedFile;
import com.repoguard.agent.review.PullRequestDiff;
import java.util.List;
import org.junit.jupiter.api.Test;

class LlmReviewQualityScorerTest {

    private final LlmReviewQualityScorer scorer = new LlmReviewQualityScorer();

    @Test
    void filtersOnlyExplicitLowFormattingObservations() {
        var diff = new PullRequestDiff("offline", "ui", 1, List.of(
            new PullRequestChangedFile("ui.ts", "modified", 1, 0, "@@ -0,0 +1 @@\n+let a=1;")));
        for (String level : List.of("LOW", "HIGH")) {
            var candidate = new ReviewFindingResult(level, "LLM", null, "ui.ts", 1,
                "Inconsistent spacing", "Use spaces around equals", "MEDIUM", "let a=1;",
                "Readability", "", false, "STYLE", "OBSERVE", "", "FORMATTING", "Always", List.of(), false, "NOT_REQUIRED");
            var result = scorer.score(ReviewResult.completed(level, List.of(candidate)), diff).findings().getFirst();
            assertThat(result.policyReason()).isEqualTo(level.equals("LOW")
                ? "llm_candidate_precheck_rejected:style_only" : "llm_candidate_requires_adversarial_verification");
        }
    }

    private ReviewFindingResult scoreAnchor(String severity, String line, String evidence) {
        var file = new PullRequestChangedFile("ui.ts", "modified", 3, 0,
            "@@ -146,0 +147,3 @@\n+  format: formatKiB\n+" + line + "\n+  {");
        var candidate = new ReviewFindingResult(severity, "LLM", null, "ui.ts", 148,
            "Unexpected closing delimiter", "Correct the object boundary", "MEDIUM", evidence,
            "Build fails", "", false, "CORRECTNESS", "OBSERVE", "", "SYNTAX", "During build", List.of(), false, "NOT_REQUIRED");
        return scorer.score(ReviewResult.completed(severity, List.of(candidate)),
            new PullRequestDiff("offline", "ui", 1, List.of(file))).findings().getFirst();
    }

    @Test
    void keepsWeakObservationCoordinatesButRequiresCorroboration() {
        for (String line : List.of("  },", "", "  ", "])", "  )")) {
            var weak = scoreAnchor("LOW", line, "Unrelated code in a different object");
            assertThat(weak.lineNumber()).isEqualTo(148);
            assertThat(weak.policyReason()).isEqualTo("llm_candidate_precheck_rejected:weak_anchor");
            assertThat(weak.verificationStatus()).isEqualTo("PRECHECK_REJECTED");
            assertThat(weak.enforcementMode()).isEqualTo("OBSERVE");
            assertThat(weak.isBlocking()).isFalse();
        }
        assertThat(scoreAnchor("LOW", "},", "Check formatKiB").verificationStatus()).isEqualTo("PRECHECK_REJECTED");
        assertThat(scoreAnchor("LOW", "},", "Extra } after format: formatKiB").verificationStatus()).isEqualTo("NOT_REQUIRED");
        assertThat(scoreAnchor("LOW", "catch (Exception ex) {", "Catch masks failures").verificationStatus()).isEqualTo("NOT_REQUIRED");
        assertThat(scoreAnchor("MEDIUM", "}", "Closing brace breaks parsing").verificationStatus()).isEqualTo("PENDING");
        assertThat(scoreAnchor("HIGH", "}", "Closing brace breaks parsing").verificationStatus()).isEqualTo("PENDING");
    }

    @Test
    void requiresCompleteEvidenceForAnchoredLowObservationsWithoutEscalatingThem() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var parser = new LlmReviewResultParser(mapper, new LlmReviewJsonExtractor(),
            new LlmReviewSchemaRepairer(mapper), new LlmReviewFindingMapper(), new LlmReviewParseFailureSummarizer());
        String path = "src/retry.ts";
        var input = new PullRequestDiff("offline", "retry", 1, List.of(
            new PullRequestChangedFile(path, "modified", 1, 0, "@@ -38,0 +39 @@\n+await retryReview(task.id);")));
        var item = mapper.createObjectNode().put("filePath", path).put("lineNumber", 39)
            .put("severity", "LOW").put("confidence", "MEDIUM").put("reviewDimension", "CORRECTNESS")
            .put("message", "Stale retry").put("recommendation", "Recheck after confirmation")
            .put("issueType", "STALE_REQUEST").put("preconditions", "Filter changes during confirmation")
            .put("evidence", "Retry uses the original task after confirmation").put("impact", "Old task is queued");
        for (String missing : List.of("none", "evidence", "impact", "preconditions", "issueType")) {
            var candidate = item.deepCopy();
            candidate.remove(missing);
            var root = mapper.createObjectNode().put("riskLevel", "LOW");
            root.putArray("findings").add(candidate);
            var scored = scorer.score(parser.parse(root.toString()), input).findings().getFirst();
            assertThat(scored.lineNumber()).isEqualTo(39);
            assertThat(scored.enforcementMode()).isEqualTo("OBSERVE");
            assertThat(scored.isBlocking()).isFalse();
            boolean complete = missing.equals("none");
            assertThat(scored.verificationStatus()).as(missing).isEqualTo(complete ? "NOT_REQUIRED" : "PRECHECK_REJECTED");
            assertThat(scored.policyReason()).isEqualTo(complete ? "llm_observation_only"
                : "llm_candidate_precheck_rejected:schema_incomplete");
        }
    }

    @Test
    void countsOnlyTargetLinesAndKeepsAllSegmentsForTheSameFile() {
        String file = "src/main/java/com/example/AdminController.java";
        var diff = new PullRequestDiff("octocat", "Hello-World", 1, List.of(
            new PullRequestChangedFile(file, "modified", 2, 1,
                "@@ -1 +7,2 @@\n---counter;\n\\ No newline at end of file\n+++counter;\n+save();"),
            new PullRequestChangedFile(file, "modified", 1, 0, "@@ -19,0 +20 @@\n+other();"),
            new PullRequestChangedFile(file.toLowerCase(java.util.Locale.ROOT), "modified", 1, 0, "@@ -8,0 +9 @@\n+different();")
        ));
        for (int line : List.of(7, 8, 20, 9)) {
            var row = finding(file, line, "Missing authorization check", "Require authorization");
            var scored = scorer.score(ReviewResult.completed("HIGH", List.of(row)), diff).findings().getFirst();
            if (line == 9) {
                assertThat(scored.lineNumber()).isNull();
                assertThat(scored.policyReason()).isEqualTo("llm_candidate_precheck_rejected:not_changed_line:9");
            } else {
                assertThat(scored.lineNumber()).isEqualTo(line);
            }
        }
    }

    @Test
    void assignsHighConfidenceWhenFindingReferencesAddedDiffLine() {
        ReviewResult result = scorer.score(
            ReviewResult.completed("HIGH", List.of(finding(
                "src/main/java/com/example/AdminController.java",
                12,
                "Admin endpoint is missing authorization checks",
                "Require an ADMIN role before executing the handler"
            ))),
            diff("""
                @@ -8,6 +10,8 @@ public void updateSettings() {
                 public void updateSettings() {
                +    audit.log("settings update");
                +    saveSettings();
                 }
                """)
        );

        ReviewFindingResult finding = result.findings().getFirst();
        assertThat(result.riskLevel()).isEqualTo("MEDIUM");
        assertThat(finding.lineNumber()).isEqualTo(12);
        assertThat(finding.confidence()).isEqualTo("HIGH");
        assertThat(finding.verificationStatus()).isEqualTo("PENDING");
        assertThat(finding.isBlocking()).isFalse();
        assertThat(finding.evidence()).contains(
            "LLM quality score=100",
            "diffFile=matched",
            "diffLine=added_line"
        );
    }

    @Test
    void queuesGroundedMediumCandidateForAdversarialVerification() {
        ReviewFindingResult candidate = finding(
            "src/main/java/com/example/AdminController.java",
            12,
            "Admin endpoint is missing authorization checks",
            "Require an ADMIN role before executing the handler"
        );
        candidate = new ReviewFindingResult(
            "MEDIUM", candidate.source(), candidate.ruleId(), candidate.filePath(), candidate.lineNumber(),
            candidate.message(), candidate.recommendation(), candidate.confidence(), candidate.evidence(),
            candidate.impact(), candidate.fixExample(), false, candidate.reviewDimension(), candidate.enforcementMode(),
            candidate.policyReason(), candidate.issueType(), candidate.preconditions(), candidate.relatedFiles(),
            false, candidate.verificationStatus(), candidate.provenance()
        );

        ReviewFindingResult finding = scorer.score(
            ReviewResult.completed("MEDIUM", List.of(candidate)),
            diff("@@ -11,0 +12,1 @@\n+saveSettings();")
        ).findings().getFirst();

        assertThat(finding.severity()).isEqualTo("MEDIUM");
        assertThat(finding.verificationStatus()).isEqualTo("PENDING");
        assertThat(finding.enforcementMode()).isEqualTo("COMMENT");
        assertThat(finding.blockingCandidate()).isFalse();
    }

    @Test
    void clearsLineNumberAndDowngradesConfidenceWhenFileIsMissingFromDiff() {
        ReviewResult result = scorer.score(
            ReviewResult.completed("HIGH", List.of(finding(
                "src/main/java/com/example/OtherController.java",
                12,
                "Admin endpoint is missing authorization checks",
                "Require an ADMIN role before executing the handler"
            ))),
            diff("""
                @@ -8,6 +10,8 @@ public void updateSettings() {
                 public void updateSettings() {
                +    audit.log("settings update");
                +    saveSettings();
                 }
                """)
        );

        ReviewFindingResult finding = result.findings().getFirst();
        assertThat(finding.lineNumber()).isNull();
        assertThat(finding.confidence()).isEqualTo("LOW");
        assertThat(finding.evidence()).contains("diffFile=missing", "diffLine=file_not_in_diff");
    }

    @Test
    void clearsLineNumberWhenLineDoesNotPointToAddedDiffLine() {
        ReviewResult result = scorer.score(
            ReviewResult.completed("MEDIUM", List.of(finding(
                "src/main/java/com/example/AdminController.java",
                14,
                "Admin endpoint is missing authorization checks",
                "Require an ADMIN role before executing the handler"
            ))),
            diff("""
                @@ -8,6 +10,8 @@ public void updateSettings() {
                 public void updateSettings() {
                +    audit.log("settings update");
                +    saveSettings();
                 }
                """)
        );

        ReviewFindingResult finding = result.findings().getFirst();
        assertThat(finding.lineNumber()).isNull();
        assertThat(finding.confidence()).isEqualTo("MEDIUM");
        assertThat(finding.evidence()).contains("diffFile=matched", "diffLine=not_changed_line");
    }

    @Test
    void missingExactHeadContextStillQueuesGroundedCandidateForFullDiffVerification() {
        ReviewFindingResult candidate = finding(
            "src/main/java/com/example/AdminController.java",
            12,
            "Admin endpoint is missing authorization checks",
            "Require an ADMIN role before executing the handler"
        );
        LlmReviewContext context = new LlmReviewContext(
            List.of(),
            "",
            List.of(new LlmReviewContext.ContextLimitation(
                candidate.filePath(),
                "UNAVAILABLE",
                "fetch_failed"
            )),
            false,
            24_000,
            8
        );

        ReviewFindingResult finding = scorer.score(
            ReviewResult.completed("HIGH", List.of(candidate)),
            diff("""
                @@ -8,6 +10,8 @@ public void updateSettings() {
                 public void updateSettings() {
                +    audit.log("settings update");
                +    saveSettings();
                 }
                """),
            context
        ).findings().getFirst();

        assertThat(finding.severity()).isEqualTo("MEDIUM");
        assertThat(finding.confidence()).isEqualTo("MEDIUM");
        assertThat(finding.enforcementMode()).isEqualTo("COMMENT");
        assertThat(finding.verificationStatus()).isEqualTo("PENDING");
        assertThat(finding.blockingCandidate()).isTrue();
        assertThat(finding.evidence()).contains("LLM quality score=65", "context=unavailable");
    }

    @Test
    void leavesRuleFindingsUnchanged() {
        ReviewFindingResult ruleFinding = new ReviewFindingResult(
            "HIGH",
            "RULE",
            "RG-AUTH-001",
            "src/main/java/com/example/AdminController.java",
            14,
            "Rule finding",
            "Fix it"
        );

        ReviewResult result = scorer.score(ReviewResult.completed("HIGH", List.of(ruleFinding)), diff(""));

        assertThat(result.findings().getFirst()).isSameAs(ruleFinding);
    }

    private ReviewFindingResult finding(String filePath, Integer lineNumber, String message, String recommendation) {
        return new ReviewFindingResult(
            "HIGH",
            "LLM",
            null,
            filePath,
            lineNumber,
            message,
            recommendation,
            "HIGH",
            "POST /admin reaches the handler without an authorization guard",
            "Unauthorized callers can invoke the administrative write operation",
            recommendation,
            false,
            "SECURITY",
            EnforcementMode.OBSERVE.name(),
            "llm_candidate_unscored",
            "MISSING_AUTHORIZATION",
            "The route is reachable without an upstream authorization filter",
            List.of("src/main/java/com/example/SecurityConfig.java"),
            true,
            LlmVerificationStatus.NOT_REQUIRED.name()
        );
    }

    private PullRequestDiff diff(String patch) {
        return new PullRequestDiff("octocat", "Hello-World", 1, List.of(
            new PullRequestChangedFile(
                "src/main/java/com/example/AdminController.java",
                "modified",
                2,
                0,
                patch
            )
        ));
    }
}
