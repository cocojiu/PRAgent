package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import com.repoguard.agent.review.ReviewFindingResult.DiagnosticHint;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Fixed candidates exercise parser and precheck only. No provider calls or release evidence. */
class LlmBehaviorPairReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Sample(int pr, String head, String path, String patch, List<Integer> anchors, String needle) {
        PullRequestDiff diff() {
            int added = (int) patch.lines().filter(l -> l.startsWith("+")).count();
            int removed = (int) patch.lines().filter(l -> l.startsWith("-")).count();
            var file = new PullRequestChangedFile(path, "modified", added, removed, patch);
            return new PullRequestDiff("cocojiu", "PRAgent", pr, head, List.of(file));
        }

        List<Integer> matches(String fragment) {
            var matches = new ArrayList<Integer>();
            int line = 0;
            for (String row : patch.lines().toList()) {
                if (row.startsWith("@@ ")) {
                    line = Integer.parseInt(row.split(" ")[2].substring(1).split(",")[0]);
                } else if (row.startsWith("+") || row.startsWith(" ")) {
                    if (row.startsWith("+") && row.contains(fragment)) matches.add(line);
                    line++;
                }
            }
            return matches;
        }
    }

    private record Pair(String id, String problem, String trigger, String remedy, Sample introduced, Sample repaired) {}
    private record Corpus(List<Pair> pairs, Sample ruleControl, Sample anchorControl) {}

    private static Corpus corpus() throws IOException {
        try (var stream = LlmBehaviorPairReplayTest.class.getResourceAsStream("/review-quality/behavior-pairs.json")) {
            return JSON.readValue(stream, Corpus.class);
        }
    }

    static Stream<Pair> pairs() throws IOException {
        var pairs = corpus().pairs();
        assertThat(pairs).extracting(Pair::id).containsExactlyInAnyOrder(
            "decrypt-option", "restore-readiness", "dump-equality", "zero-byte-inventory");
        return pairs.stream();
    }

    @ParameterizedTest(name = "historical pair {index}")
    @MethodSource("pairs")
    void distinguishesIntroductionFromRepair(Pair pair) {
        var before = pair.introduced();
        var after = pair.repaired();
        for (Sample sample : List.of(before, after)) {
            assertThat(sample.head()).matches("[a-f0-9]{40}");
            assertThat(sample.matches(sample.needle())).as(pair.id()).isNotEmpty().isEqualTo(sample.anchors());
        }
        assertThat(after.path()).isEqualTo(before.path());
        assertThat(after.patch().lines().anyMatch(row -> row.startsWith("-") && row.contains(before.needle()))).isTrue();
        assertThat(after.matches(before.needle())).isEmpty();
        assertThat(before.matches(after.needle())).isEmpty();
        for (int line : before.anchors()) {
            var hit = replay(before, line, "MEDIUM", before.needle(), pair.problem(), pair.trigger(), pair.remedy());
            assertThat(hit.filePath()).isEqualTo(before.path());
            assertThat(hit.lineNumber()).isEqualTo(line);
            assertThat(hit.verificationStatus()).isEqualTo("PENDING");
            assertThat(hit.isBlocking()).isFalse();
        }
    }

    @Test
    void broadCatchIsRuleEvidenceOnly() throws IOException {
        var sample = corpus().ruleControl();
        assertThat(sample.matches(sample.needle())).containsExactly(38);
        assertThat(sample.patch()).contains("throw new IllegalStateException", "failureSummary(content, ex), ex)");
        var factory = new RuleMatchFactory();
        var rules = new ReviewRuleRegistry(ReviewRuleTestFixtures.defaultLineRules(factory),
            ReviewRuleTestFixtures.defaultPullRequestRules(factory));
        var reviewer = new RuleBasedPullRequestReviewer(ReviewRuleTestFixtures::defaultSettings, rules,
            new FindingPolicyResolver(), new ReviewFindingFactory(), new ReviewFindingSemanticDeduplicator(),
            new ServerRiskAggregator(), new DeclarativeRuleMatcher(new DeclarativeRulePolicy()));
        assertThat(reviewer.review(sample.diff()).findings()).anySatisfy(hit -> {
            assertThat(hit.source()).isEqualTo("RULE");
            assertThat(hit.ruleId()).isEqualTo("RG-JAVA-001");
            assertThat(hit.lineNumber()).isEqualTo(38);
        });
    }

    @Test
    void onlyEvidenceChangesAtTheSameDelimiter() throws IOException {
        var sample = corpus().anchorControl();
        assertThat(sample.matches(sample.needle())).containsExactly(148);
        for (String evidence : List.of("Unrelated claim", "Extra delimiter after format: formatKiB")) {
            var hit = replay(sample, 148, "LOW", evidence, "Check object boundary", "During build", "Check the delimiter");
            assertThat(hit.lineNumber()).isEqualTo(148);
            assertThat(hit.isBlocking()).isFalse();
            if (evidence.startsWith("Unrelated")) {
                assertThat(hit.policyReason()).isEqualTo("llm_candidate_precheck_rejected:weak_anchor");
                assertThat(hit.verificationStatus()).isEqualTo("PRECHECK_REJECTED");
            } else {
                assertThat(hit.verificationStatus()).isEqualTo("NOT_REQUIRED");
            }
        }
    }

    @Test
    void diagnosticHintsRequireUniqueNearbyEvidenceAndNeverMoveTheOriginalAnchor() throws IOException {
        var pairs = corpus().pairs();
        for (int[] test : List.of(new int[]{2, 370, 371}, new int[]{0, 289, 287}, new int[]{3, 110, 110})) {
            var sample = pairs.get(test[0]).introduced();
            String evidence = LlmReviewQualityScorer.diagnosticAdditions(sample.patch()).get(test[2]).substring(1).strip();
            var row = replay(sample, test[1], "MEDIUM", evidence, "Unsupported option PRIVATE_VALUE",
                "During initialization PRIVATE_VALUE", "Check the input");
            var hint = DiagnosticHint.from(row, sample.patch());
            assertThat(hint).isEqualTo(new DiagnosticHint("COMPATIBILITY", "STARTUP", test[2], null, null));
            assertThat(JSON.writeValueAsString(hint)).doesNotContain("PRIVATE_VALUE", sample.path(), evidence);
            assertThat(row.lineNumber()).isEqualTo(test[1]);
            assertThat(DiagnosticHint.from(row, sample.patch() + "\n@@ -0,0 +" + (test[1] - 1) + " @@\n+" + evidence).line()).isNull();
            assertThat(DiagnosticHint.from(row, null).line()).isNull();
        }
        var sample = pairs.get(0).introduced();
        var lines = LlmReviewQualityScorer.diagnosticAdditions(sample.patch());
        String quote = lines.get(287).substring(1).strip();
        for (int original : List.of(283, 288, 430)) {
            String evidence = original == 288 ? quote + "\n" + lines.get(289).substring(1).strip() : quote;
            var row = replay(sample, original, "MEDIUM", evidence, "Unknown", "Unknown", "Inspect");
            assertThat(DiagnosticHint.from(row, sample.patch()).line()).isNull();
        }
    }

    @Test
    void separatesSourceEvidenceFromTheUniqueLaterComparison() throws IOException {
        var sample = corpus().pairs().get(2).introduced();
        var additions = LlmReviewQualityScorer.diagnosticAdditions(sample.patch());
        for (int source : List.of(286, 370)) {
            String quote = additions.get(source).substring(1).strip();
            var row = replay(sample, source, "MEDIUM", quote, "Checksum mismatch", "Restore", "Review");
            var hint = DiagnosticHint.from(row, sample.patch());
            assertThat(hint.line()).isEqualTo(source);
            assertThat(hint.decisionLine()).isEqualTo(371);
            assertThat(hint.matchReason()).isNull();
            assertThat(DiagnosticHint.from(row, sample.patch().replace(additions.get(371), " unchanged")).matchReason())
                .isEqualTo("NO_COMPARISON");
            var unsupported = replay(sample, source, "MEDIUM", "unrelated", "Checksum mismatch", "Restore", "Review");
            assertThat(DiagnosticHint.from(unsupported, sample.patch()).matchReason()).isEqualTo("NO_QUOTE");
            assertThat(row.lineNumber()).isEqualTo(source);
            String suffix = "\n@@ -0,0 +500 @@\n";
            assertThat(DiagnosticHint.from(row, sample.patch() + suffix + additions.get(371)).matchReason()).isEqualTo("MULTIPLE_COMPARISONS");
            assertThat(DiagnosticHint.from(row, sample.patch() + suffix + "+" + quote).matchReason()).isEqualTo("REASSIGNED");
            assertThat(DiagnosticHint.from(row, sample.patch().replace(additions.get(371), " unchanged")).decisionLine()).isNull();
            assertThat(DiagnosticHint.from(replay(sample, source, "MEDIUM", quote, "Startup", "Start", "Review"),
                sample.patch()).decisionLine()).isNull();
        }
    }

    private ReviewFindingResult replay(Sample sample, int line, String severity, String evidence,
                                       String problem, String trigger, String remedy) {
        var parser = new LlmReviewResultParser(JSON, new LlmReviewJsonExtractor(),
            new LlmReviewSchemaRepairer(JSON), new LlmReviewFindingMapper(), new LlmReviewParseFailureSummarizer());
        var root = JSON.createObjectNode().put("riskLevel", severity);
        root.putArray("findings").addObject().put("filePath", sample.path()).put("lineNumber", line)
            .put("severity", severity).put("confidence", "MEDIUM").put("reviewDimension", "CORRECTNESS")
            .put("issueType", "BEHAVIOR_REGRESSION").put("message", problem).put("recommendation", remedy)
            .put("evidence", evidence).put("impact", problem).put("preconditions", trigger);
        var hits = new LlmReviewQualityScorer().score(parser.parse(root.toString()), sample.diff()).findings();
        assertThat(hits).hasSize(1);
        return hits.getFirst();
    }
}
