package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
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
