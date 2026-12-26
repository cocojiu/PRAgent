package com.repoguard.agent.review;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
class LlmReviewQualityScorer {

    private static final Pattern HUNK_HEADER = Pattern.compile("^@@\\s+-\\d+(?:,\\d+)?\\s+\\+(\\d+)(?:,\\d+)?\\s+@@.*$");
    private final ReviewFindingSemanticDeduplicator findingDeduplicator;
    private final ServerRiskAggregator riskAggregator;

    LlmReviewQualityScorer() {
        this(new ReviewFindingSemanticDeduplicator(), new ServerRiskAggregator());
    }

    @Autowired
    LlmReviewQualityScorer(
        ReviewFindingSemanticDeduplicator findingDeduplicator,
        ServerRiskAggregator riskAggregator
    ) {
        this.findingDeduplicator = findingDeduplicator;
        this.riskAggregator = riskAggregator;
    }

    ReviewResult score(ReviewResult review, PullRequestDiff diff) {
        return score(review, diff, null);
    }

    ReviewResult score(ReviewResult review, PullRequestDiff diff, LlmReviewContext promptContext) {
        if (review == null) {
            return review;
        }
        if (review.findings() == null || review.findings().isEmpty()) {
            return ReviewResult.completed("INFO", List.of());
        }

        DiffLineIndex diffLineIndex = DiffLineIndex.from(diff);
        List<ReviewFindingResult> scoredFindings = new ArrayList<>();
        for (ReviewFindingResult finding : review.findings()) {
            if (!"LLM".equalsIgnoreCase(finding.source())) {
                scoredFindings.add(finding);
                continue;
            }
            scoredFindings.add(scoreFinding(finding, diffLineIndex, promptContext));
        }
        List<ReviewFindingResult> uniqueFindings = findingDeduplicator.deduplicate(scoredFindings);
        return ReviewResult.completed(riskAggregator.aggregate(uniqueFindings), uniqueFindings);
    }

    private ReviewFindingResult scoreFinding(
        ReviewFindingResult finding,
        DiffLineIndex diffLineIndex,
        LlmReviewContext promptContext
    ) {
        Map<Integer, String> addedLines = diffLineIndex.addedLinesByFile().get(normalizePath(finding.filePath()));
        boolean fileExists = addedLines != null;
        LineCheck lineCheck = checkLine(finding.lineNumber(), addedLines);
        boolean schemaComplete = completeCandidateSchema(finding);
        boolean contextUnavailable = promptContext != null
            && (!promptContext.hasSliceFor(finding.filePath()) || promptContext.unavailableFor(finding.filePath()));
        int rawScore = qualityScore(finding, fileExists, lineCheck);
        int score = effectiveScore(rawScore, finding.confidence(), schemaComplete, contextUnavailable);
        String evidence = appendQualityEvidence(
            finding.evidence(),
            score,
            fileExists,
            lineCheck,
            schemaComplete,
            contextUnavailable
        );
        Integer lineNumber = lineCheck.validAddedLine() ? finding.lineNumber() : null;
        boolean verificationCandidate = requiresVerification(finding.severity()) || finding.blockingCandidate();
        boolean strongEvidence = lineCheck.validAddedLine()
            && score >= 80
            && schemaComplete
            && !contextUnavailable;
        String severity = effectiveSeverity(finding.severity(), strongEvidence);
        boolean verificationPending = verificationCandidate && lineCheck.validAddedLine() && schemaComplete;
        boolean lowObservation = !verificationCandidate && "LOW".equalsIgnoreCase(finding.severity()) && lineCheck.validAddedLine();
        boolean weakAnchor = lowObservation && schemaComplete && lacksAnchorEvidence(finding, addedLines);
        boolean styleOnly = lowObservation && "STYLE".equalsIgnoreCase(finding.reviewDimension())
            && "FORMATTING".equalsIgnoreCase(finding.issueType());
        boolean precheckRejected = styleOnly || !verificationPending && (verificationCandidate || lowObservation && (!schemaComplete || weakAnchor));
        String enforcementMode = verificationPending
            ? EnforcementMode.COMMENT.name()
            : EnforcementMode.OBSERVE.name();
        String policyReason = verificationPending
            ? "llm_candidate_requires_adversarial_verification"
            : precheckRejected
                ? "llm_candidate_precheck_rejected:" + (styleOnly ? "style_only" : weakAnchor ? "weak_anchor"
                    : lineCheck.validAddedLine() ? "schema_incomplete" : lineCheck.reason())
                : "llm_observation_only";
        if (!lineCheck.validAddedLine()) {
            if (!verificationCandidate) policyReason += ":" + lineCheck.reason();
            if (finding.lineNumber() != null && finding.lineNumber() > 0) policyReason += ":" + finding.lineNumber();
        }
        String verificationStatus = verificationPending
            ? LlmVerificationStatus.PENDING.name()
            : precheckRejected
                ? LlmVerificationStatus.PRECHECK_REJECTED.name()
                : LlmVerificationStatus.NOT_REQUIRED.name();

        return new ReviewFindingResult(
            severity, finding.source(), finding.ruleId(), finding.filePath(), lineNumber, finding.message(),
            finding.recommendation(), confidence(score), evidence, finding.impact(), finding.fixExample(), false,
            finding.reviewDimension(), enforcementMode, policyReason, finding.issueType(),
            finding.preconditions(), finding.relatedFiles(), verificationPending && finding.blockingCandidate(),
            verificationStatus, finding.provenance()
        );
    }

    private boolean completeCandidateSchema(ReviewFindingResult finding) {
        return StringUtils.hasText(finding.issueType())
            && !"GENERAL".equalsIgnoreCase(finding.issueType())
            && StringUtils.hasText(finding.evidence())
            && StringUtils.hasText(finding.preconditions())
            && StringUtils.hasText(finding.impact())
            && StringUtils.hasText(finding.reviewDimension());
    }

    private int effectiveScore(
        int score,
        String declaredConfidence,
        boolean schemaComplete,
        boolean contextUnavailable
    ) {
        int effective = score;
        if (!schemaComplete || contextUnavailable) {
            effective = Math.min(effective, 65);
        }
        if ("LOW".equalsIgnoreCase(declaredConfidence)) {
            effective = Math.min(effective, 54);
        } else if (!"HIGH".equalsIgnoreCase(declaredConfidence)) {
            effective = Math.min(effective, 79);
        }
        return effective;
    }

    private boolean requiresVerification(String severity) {
        return "MEDIUM".equalsIgnoreCase(severity) || "HIGH".equalsIgnoreCase(severity) || "CRITICAL".equalsIgnoreCase(severity);
    }

    private String effectiveSeverity(String severity, boolean strongEvidence) {
        if (strongEvidence || severity == null) {
            return severity;
        }
        return switch (severity.trim().toUpperCase(Locale.ROOT)) {
            case "CRITICAL", "HIGH" -> "MEDIUM";
            default -> severity;
        };
    }

    private LineCheck checkLine(Integer line, Map<Integer, String> addedLines) {
        if (line == null) return new LineCheck(false, "missing");
        if (line < 1) return new LineCheck(false, "invalid");
        if (addedLines == null) return new LineCheck(false, "file_not_in_diff");
        return addedLines.containsKey(line)
            ? new LineCheck(true, "added_line")
            : new LineCheck(false, "not_changed_line");
    }

    private static final Pattern DELIMITERS = Pattern.compile("[\\s{}(),\\[\\]]*");

    private boolean lacksAnchorEvidence(ReviewFindingResult finding, Map<Integer, String> additions) {
        int line = finding.lineNumber();
        if (!DELIMITERS.matcher(additions.get(line).substring(1).strip()).matches()) return false;
        for (int neighbor : new int[] {line - 1, line + 1}) {
            String code = additions.getOrDefault(neighbor, "+").substring(1).strip();
            if (code.startsWith("//") || code.startsWith("/*") || code.startsWith("#")) continue;
            if (code.length() >= 4 && code.chars().anyMatch(Character::isLetterOrDigit)
                && finding.evidence().contains(code)) return false;
        }
        return true;
    }

    private int qualityScore(ReviewFindingResult finding, boolean fileExists, LineCheck lineCheck) {
        int score = fileExists ? 30 : 0;
        score += lineCheck.validAddedLine() ? 30 : "missing".equals(lineCheck.reason()) ? 10 : 0;
        if (hasSubstantiveText(finding.message())) score += 20;
        if (hasSubstantiveText(finding.recommendation())) score += 15;
        if (StringUtils.hasText(finding.evidence())) score += 5;
        return Math.min(100, score);
    }

    private boolean hasSubstantiveText(String value) {
        return StringUtils.hasText(value) && value.trim().length() >= 12;
    }

    private String confidence(int score) {
        if (score >= 80) {
            return "HIGH";
        }
        if (score >= 55) {
            return "MEDIUM";
        }
        return "LOW";
    }

    private String appendQualityEvidence(
        String evidence,
        int score,
        boolean fileExists,
        LineCheck lineCheck,
        boolean schemaComplete,
        boolean contextUnavailable
    ) {
        String quality = "LLM quality score=" + score
            + "; diffFile=" + (fileExists ? "matched" : "missing")
            + "; diffLine=" + lineCheck.reason()
            + "; schema=" + (schemaComplete ? "complete" : "incomplete")
            + "; context=" + (contextUnavailable ? "unavailable" : "available_or_legacy");
        if (!StringUtils.hasText(evidence)) {
            return quality;
        }
        if (evidence.contains("LLM quality score=")) {
            return evidence;
        }
        return evidence.trim() + " | " + quality;
    }

    private static String normalizePath(String path) {
        return path == null ? "" : path.replace('\\', '/');
    }

    private record LineCheck(boolean validAddedLine, String reason) {
    }

    static Map<Integer, String> diagnosticAdditions(String patch) {
        Map<Integer, String> lines = new LinkedHashMap<>();
        DiffLineIndex.parseAddedLines(patch, lines);
        return lines;
    }

    private record DiffLineIndex(Map<String, Map<Integer, String>> addedLinesByFile) {
        static DiffLineIndex from(PullRequestDiff diff) {
            Map<String, Map<Integer, String>> files = new LinkedHashMap<>();
            if (diff == null) return new DiffLineIndex(files);
            for (PullRequestChangedFile file : diff.files()) {
                parseAddedLines(file.patch(), files.computeIfAbsent(normalizePath(file.filename()), key -> new LinkedHashMap<>()));
            }
            return new DiffLineIndex(files);
        }

        private static void parseAddedLines(String patch, Map<Integer, String> addedLines) {
            if (!StringUtils.hasText(patch)) return;
            Integer newLine = null;
            for (String line : patch.split("\\R")) {
                Matcher matcher = HUNK_HEADER.matcher(line);
                if (matcher.matches()) {
                    try {
                        newLine = Integer.parseInt(matcher.group(1));
                    } catch (NumberFormatException ignored) {
                        newLine = null;
                    }
                    continue;
                }
                if (newLine == null || newLine <= 0) {
                    continue;
                }
                if (line.startsWith("+")) {
                    addedLines.put(newLine++, line);
                } else if (line.startsWith(" ")) {
                    // Only context and additions advance the target side of a unified diff.
                    newLine++;
                }
            }
        }
    }
}
