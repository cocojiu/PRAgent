package com.repoguard.agent.worker;

import com.repoguard.agent.review.ReviewFindingResult;
import com.repoguard.agent.worker.ReviewFindingDeduplicationKeyResolver.Anchor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
class ReviewFindingDeduplicator {

    private final ReviewFindingDeduplicationKeyResolver keyResolver;
    private final ReviewFindingMergeService mergeService;

    ReviewFindingDeduplicator(
        ReviewFindingDeduplicationKeyResolver keyResolver,
        ReviewFindingMergeService mergeService
    ) {
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
        this.mergeService = Objects.requireNonNull(mergeService, "mergeService");
    }

    List<ReviewFindingResult> deduplicate(List<ReviewFindingResult> findings) {
        if (findings == null || findings.isEmpty()) {
            return List.of();
        }
        Map<Identity, ReviewFindingResult> exact = new LinkedHashMap<>();
        for (ReviewFindingResult finding : findings) {
            Identity identity = new Identity(keyResolver.key(finding), finding.source(), finding.ruleId(),
                finding.message(), finding.evidence());
            exact.merge(identity, finding, mergeService::merge);
        }
        List<ReviewFindingResult> unique = new ArrayList<>(exact.values());
        Map<Anchor, List<Integer>> candidates = new LinkedHashMap<>();
        Map<Integer, Integer> pairs = new LinkedHashMap<>();
        for (int i = 0; i < unique.size(); i++) {
            ReviewFindingResult finding = unique.get(i);
            if (finding.lineNumber() == null || finding.lineNumber() < 1
                || finding.filePath() == null || finding.filePath().isBlank()) {
                continue;
            }
            Anchor key = keyResolver.key(finding);
            for (long line = key.line() - 2; line <= key.line() + 2; line++) {
                Anchor nearby = key.at(line);
                for (int j : candidates.getOrDefault(nearby, List.of())) {
                    if (keyResolver.sameIssue(unique.get(j), finding)) {
                        pairs.merge(i, j, (a, b) -> -1);
                        pairs.merge(j, i, (a, b) -> -1);
                    }
                }
            }
            candidates.computeIfAbsent(key, ignored -> new ArrayList<>()).add(i);
        }
        // Only merge mutual, unique matches. An ambiguous anchor (-1) retains every finding.
        List<ReviewFindingResult> results = new ArrayList<>();
        for (int i = 0; i < unique.size(); i++) {
            int other = pairs.getOrDefault(i, -1);
            if (other < 0 || pairs.get(other) != i) {
                results.add(unique.get(i));
            } else if (i < other) {
                results.add(mergeService.merge(unique.get(i), unique.get(other)));
            }
        }
        return results;
    }

    private record Identity(Anchor key, String source, String ruleId, String message, String evidence) {
    }
}
