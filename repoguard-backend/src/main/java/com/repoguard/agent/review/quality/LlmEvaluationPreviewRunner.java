package com.repoguard.agent.review.quality;

import com.repoguard.agent.entity.ReviewTask;
import com.repoguard.agent.review.LlmEvaluationBudget;
import com.repoguard.agent.review.LlmParseStatus;
import com.repoguard.agent.review.LlmPullRequestReviewer;
import com.repoguard.agent.dto.LlmEvaluationRunDto.Truncation;
import com.repoguard.agent.review.PullRequestChangedFile;
import com.repoguard.agent.review.PullRequestDiff;
import com.repoguard.agent.review.ReviewDeadline;
import com.repoguard.agent.review.ReviewFindingResult;
import com.repoguard.agent.review.ReviewResult;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Runs one external evaluation sample through the production review pipeline and reduces the
 * result to aggregate-only labels. No source, prompt or provider response is returned or stored.
 */
@Component
public class LlmEvaluationPreviewRunner {

    private final LlmPullRequestReviewer reviewer;

    public LlmEvaluationPreviewRunner(LlmPullRequestReviewer reviewer) {
        this.reviewer = Objects.requireNonNull(reviewer, "reviewer");
    }

    public LlmEvaluationObservation run(LlmEvaluationDatasetLoader.EvaluationCase sample,
        String provider, String model, ReviewDeadline deadline) {
        return run(sample, provider, model, deadline, null, null);
    }

    public LlmEvaluationObservation run(
        LlmEvaluationDatasetLoader.EvaluationCase sample,
        String provider,
        String model,
        ReviewDeadline deadline,
        LlmEvaluationBudget budget, LlmEvaluationDiagnostics.Trace trace
    ) {
        Objects.requireNonNull(sample, "sample");
        Objects.requireNonNull(deadline, "deadline");
        deadline.requireRemaining("evaluation_case");

        ReviewTask task = new ReviewTask();
        task.setPrNumber(sample.prNumber());
        task.setTitle(sample.title());
        task.setOrganization(sample.organization());
        task.setRepository(sample.repository());
        task.setCommitSha(sample.headSha());
        task.setBranchName(sample.branch());
        task.setSource("EVALUATION");
        task.setTriggerSource("EVALUATION");
        task.setStatus("EVALUATION");

        var files = sample.files().stream().map(file -> new PullRequestChangedFile(
            file.filename(), file.status(), file.additions(), file.deletions(), file.patch())).toList();
        PullRequestDiff diff = new PullRequestDiff(sample.organization(), sample.repository(),
            sample.prNumber(), sample.headSha(), files);
        ReviewResult result = budget == null
            ? reviewer.reviewForEvaluation(task, diff, deadline, provider, model)
            : reviewer.reviewForEvaluation(task, diff, deadline, provider, model, budget, trace != null && trace.compact, trace != null && trace.extended, trace == null ? null :
                new LlmPullRequestReviewer.TruncationListener() {
                    @Override public void removed(ReviewFindingResult row, boolean rejected, boolean evidence,
                        boolean preconditions, boolean validLine, boolean protectedByCode) {
                        trace.removed(sample, row, rejected, evidence, preconditions, validLine, protectedByCode);
                    }
                    @Override public void input(String shape, int raw, int discarded) {
                        trace.input(shape, raw, discarded);
                    }
                    @Override public void candidates(int parsed, int scored, int verified) {
                        trace.count(parsed, scored, verified);
                    }
                    @Override public void record(String stage, String reason, int limit, Integer thinking, Integer output,
                        Integer input, Integer index, Integer total, Integer lines, PullRequestDiff chunk) {
                        trace.accept(new Truncation(stage, reason, limit, thinking, output, input, index, total, lines,
                            fileOrdinals(diff, chunk)));
                    }
                });
        if (trace != null && result.findings() != null) trace.capture(sample, result.findings());
        return observation(sample, result);
    }

    private LlmEvaluationObservation observation(
        LlmEvaluationDatasetLoader.EvaluationCase sample,
        ReviewResult result
    ) {
        List<ReviewFindingResult> findings = result.findings() == null ? List.of() : result.findings();
        boolean predictedFinding = !findings.isEmpty();
        String predictedSeverity = findings.stream()
            .map(ReviewFindingResult::severity)
            .filter(Objects::nonNull)
            .max(Comparator.comparingInt(this::severityRank))
            .orElse("NONE");
        boolean anchorValid = !predictedFinding || findings.stream().anyMatch(
            finding -> LlmEvaluationDiagnostics.locationKey(finding).equalsIgnoreCase(normalize(sample.expectedLocationKey()))
        );
        long ruleFindings = findings.stream().filter(finding -> "RULE".equalsIgnoreCase(finding.source())).count();
        long llmFindings = findings.stream().filter(finding -> "LLM".equalsIgnoreCase(finding.source())).count();
        long verifiedFindings = findings.stream().filter(finding -> "VERIFIED".equalsIgnoreCase(finding.verificationStatus())).count();
        Integer duration = result.llmDurationMs();
        Integer totalTokens = result.llmTotalTokens();
        BigDecimal estimatedCost = result.llmEstimatedCost();
        boolean parseSucceeded = LlmParseStatus.PARSED.is(result.llmParseStatus());
        boolean commentAttempted = sample.commentPublished() != null
            || sample.commentFixed() != null
            || sample.commentIgnored() != null;
        LlmEvaluationObservation.EvaluationSplit split = split(sample.split());
        int changedLines = sample.files().stream()
            .mapToInt(file -> Math.max(0, file.additions()) + Math.max(0, file.deletions()))
            .sum();
        var context = new LlmEvaluationSampleContext(sample.language(), sample.files().size(), changedLines,
            sample.fileTypeGroup(), contextLocationKey(sample.expectedLocationKey()));
        return new LlmEvaluationObservation(sample.caseId(), sample.fileTypeGroup(), sample.expectedFinding(),
            sample.expectedSeverity(), predictedFinding, predictedSeverity, anchorValid, predictionKey(findings),
            parseSucceeded, duration == null ? 0L : duration, totalTokens == null ? 0L : totalTokens, estimatedCost,
            sample.usefulComment(), commentAttempted, sample.commentPublished(), sample.commentFixed(),
            sample.commentIgnored(), ruleFindings, llmFindings, verifiedFindings, split, sample.sourceRepositoryKey(),
            context, failureCategories(result), result.costSnapshot());
    }

    private String failureCategories(ReviewResult result) {
        String detail = Objects.toString(result.statusDetail(), "");
        String marker = "llmFailureCategories=";
        int start = detail.indexOf(marker);
        if (start < 0) return "fallback".equalsIgnoreCase(result.llmStatus()) ? "llm_fallback" : "";
        int end = detail.indexOf(';', start);
        return detail.substring(start + marker.length(), end < 0 ? detail.length() : end);
    }

    private LlmEvaluationObservation.EvaluationSplit split(String value) {
        String name = normalize(value).toUpperCase(Locale.ROOT);
        return java.util.Arrays.stream(LlmEvaluationObservation.EvaluationSplit.values())
            .filter(split -> split.name().equals(name)).findFirst().orElse(LlmEvaluationObservation.EvaluationSplit.UNSPECIFIED);
    }

    static List<Integer> fileOrdinals(PullRequestDiff original, PullRequestDiff chunk) {
        if (chunk == null) return List.of();
        var paths = original.files().stream().map(PullRequestChangedFile::filename).toList();
        return chunk.files().stream().map(file -> paths.indexOf(file.filename()) + 1)
            .filter(index -> index > 0).distinct().limit(10).toList();
    }

    private String predictionKey(List<ReviewFindingResult> findings) {
        if (findings.isEmpty()) {
            return "";
        }
        String value = findings.stream()
            .map(finding -> normalize(finding.ruleId()) + "|"
                + normalize(finding.filePath()) + "|"
                + (finding.lineNumber() == null ? "" : finding.lineNumber()) + "|"
                + normalize(finding.severity()))
            .sorted()
            .reduce((first, second) -> first + "\n" + second)
            .orElse("");
        return sha256(value);
    }

    private String contextLocationKey(String value) {
        String normalized = normalize(value);
        return normalized.isEmpty() ? "" : sha256(normalized);
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required for evaluation prediction keys", ex);
        }
    }

    private static final List<String> SEVERITIES = List.of("LOW", "MEDIUM", "HIGH", "CRITICAL");

    private int severityRank(String severity) {
        return SEVERITIES.indexOf(normalize(severity).toUpperCase(Locale.ROOT));
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
