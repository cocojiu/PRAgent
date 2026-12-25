package com.repoguard.agent.review.quality;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.common.BusinessException;
import com.repoguard.agent.common.ErrorCode;
import com.repoguard.agent.dto.LlmEvaluationRunDto.Diagnostics;
import com.repoguard.agent.dto.LlmEvaluationRunDto.CandidateCounts;
import com.repoguard.agent.dto.LlmEvaluationRunDto.InputCounts;
import com.repoguard.agent.dto.LlmEvaluationRunDto.RemovedCandidate;
import com.repoguard.agent.dto.LlmEvaluationRunDto.SampleDiagnostic;
import com.repoguard.agent.dto.LlmEvaluationRunDto.FindingSignal;
import com.repoguard.agent.review.ReviewFindingResult;
import com.repoguard.agent.review.ReviewFindingResult.DiagnosticHint;
import java.util.LinkedHashSet;
import com.repoguard.agent.dto.LlmEvaluationRunDto.Truncation;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Bounded diagnostic metadata only: never serialize evaluation cases or provider payloads. */
final class LlmEvaluationDiagnostics {
    private LlmEvaluationDiagnostics() { }

    static String locationKey(ReviewFindingResult finding) {
        String path = finding.filePath() == null ? "" : finding.filePath().trim();
        return path + ":" + (finding.lineNumber() == null ? "" : finding.lineNumber());
    }

    static final class Trace implements java.util.function.Consumer<Truncation> {
        final List<Truncation> limits = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        private List<FindingSignal> signals;
        private Integer excludedModelCount;
        private Boolean retainedFinding;
        private Boolean modelLocationHit;
        private Boolean ruleLocationHit;
        private volatile CandidateCounts counts;
        volatile InputCounts inputs;
        private final List<RemovedCandidate> removed = new java.util.ArrayList<>();

        synchronized void removed(LlmEvaluationDatasetLoader.EvaluationCase sample, ReviewFindingResult row,
            boolean rejected, boolean evidence, boolean preconditions, boolean validLine, boolean protectedByCode) {
            if (removed.size() >= 10) return;
            int index = sample.files().stream().map(file -> file.filename()).toList().indexOf(row.filePath());
            removed.add(new RemovedCandidate(index < 0 ? null : index + 1, row.lineNumber(),
                DiagnosticHint.from(row, null).issue(), rejected, evidence, preconditions, validLine, protectedByCode));
        }

        synchronized void input(String shape, int raw, int discarded) {
            var c = inputs == null ? new InputCounts(0, 0, 0, 0, 0, 0, 0, 0) : inputs;
            inputs = new InputCounts(c.raw() + raw, c.emptyArrays() + ("EMPTY".equals(shape) ? 1 : 0),
                c.missing() + ("MISSING".equals(shape) ? 1 : 0), c.nullFields() + ("NULL".equals(shape) ? 1 : 0),
                c.invalid() + ("INVALID".equals(shape) ? 1 : 0), c.singleObjects() + ("SINGLE".equals(shape) ? 1 : 0),
                c.discarded() + discarded, c.failures() + ("FAILED".equals(shape) ? 1 : 0));
        }

        synchronized void count(int parsed, int scored, int verified) {
            var previous = counts == null ? new CandidateCounts(0, 0, 0) : counts;
            counts = new CandidateCounts(previous.parsed() + parsed, previous.scored() + scored,
                previous.afterVerification() + verified);
        }

        private static boolean excluded(ReviewFindingResult row) {
            return row.lineNumber() == null || row.lineNumber() <= 0
                || "PRECHECK_REJECTED".equalsIgnoreCase(row.verificationStatus())
                || "REJECTED".equalsIgnoreCase(row.verificationStatus());
        }
        private static final java.util.regex.Pattern ANCHOR = java.util.regex.Pattern.compile(
            "llm_(?:candidate_precheck_rejected|observation_only):(missing|invalid|file_not_in_diff|not_changed_line|schema_incomplete|weak_anchor)(?::([0-9]{1,10}))?");
        final boolean compact, extended, blind;
        Trace() { this(null); }
        Trace(Diagnostics run) { this(run, false); }
        Trace(Diagnostics run, boolean blind) {
            this.blind = blind;
            compact = run != null && com.repoguard.agent.review.LlmReviewVersions.COMPACT_PROMPT.equals(run.promptVersion());
            extended = run != null && run.extendedChunkOutput();
        }

        @Override public void accept(Truncation limit) { limits.add(limit); }

        void capture(LlmEvaluationDatasetLoader.EvaluationCase sample, List<ReviewFindingResult> findings) {
            var paths = sample.files().stream().map(file -> file.filename()).toList();
            // Count before limiting the display. Keep raw predictions for historical and release metrics.
            excludedModelCount = (int) findings.stream().filter(row -> "LLM".equalsIgnoreCase(row.source()))
                .filter(Trace::excluded).count();
            String expected = sample.expectedLocationKey();
            if (sample.expectedFinding() && expected != null && !expected.isBlank()) {
                var matches = findings.stream().filter(row -> row.lineNumber() != null && row.lineNumber() > 0
                    && locationKey(row).equalsIgnoreCase(expected.trim())).toList();
                modelLocationHit = matches.stream().anyMatch(row -> "LLM".equalsIgnoreCase(row.source()) && !excluded(row));
                ruleLocationHit = matches.stream().anyMatch(row -> "RULE".equalsIgnoreCase(row.source()));
            }
            retainedFinding = findings.size() > excludedModelCount;
            signals = findings.stream().limit(10).map(row -> {
                int index = row.filePath() == null ? -1 : paths.indexOf(row.filePath());
                var match = ANCHOR.matcher(java.util.Objects.toString(row.policyReason(), ""));
                boolean matched = "LLM".equalsIgnoreCase(row.source()) && match.matches();
                long reported = matched && match.group(2) != null ? Long.parseLong(match.group(2)) : 0;
                var hint = DiagnosticHint.from(row, index < 0 ? null : sample.files().get(index).patch());
                return new FindingSignal(tag(row.source(), "RULE|LLM"),
                    tag(row.reviewDimension(), "SECURITY|CORRECTNESS|RELIABILITY|DATA|CONCURRENCY|OPERABILITY"),
                    tag(row.severity(), "LOW|MEDIUM|HIGH|CRITICAL"), tag(row.confidence(), "LOW|MEDIUM|HIGH"),
                    tag(row.verificationStatus(), "NOT_REQUIRED|PENDING|VERIFIED|REJECTED|UNCERTAIN|UNAVAILABLE|PRECHECK_REJECTED|LIMIT_EXCEEDED"),
                    index < 0 ? null : index + 1, row.lineNumber() != null && row.lineNumber() > 0 ? row.lineNumber() : null,
                    matched ? match.group(1) : null, reported > 0 && reported <= Integer.MAX_VALUE ? (int) reported : null,
                    hint.issue(), hint.trigger(), hint.line(), hint.decisionLine(), hint.matchReason());
            }).toList();
        }

        private String tag(String raw, String allowed) {
            String value = raw == null ? "" : raw.trim().toUpperCase(java.util.Locale.ROOT);
            return value.matches(allowed) ? value : "UNKNOWN";
        }
    }

    static List<String> validate(List<String> ids) {
        if (ids == null) return null;
        if (ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(
            id -> id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "诊断样本 ID 必须为 1 至 100 个有效标识");
        }
        return List.copyOf(new LinkedHashSet<>(ids));
    }

    static Diagnostics initialize(List<String> ids, String promptVersion, boolean extended) {
        return ids == null ? null : new Diagnostics(ids, ids.stream()
            .map(id -> new SampleDiagnostic(id, "QUEUED", null, 0, null, "UNKNOWN", "UNKNOWN")).toList(), null, promptVersion, extended);
    }

    static List<LlmEvaluationDatasetLoader.EvaluationCase> select(
        LlmEvaluationDatasetLoader.Dataset dataset, Diagnostics diagnostics
    ) {
        if (diagnostics == null && dataset.metadata().kind() == LlmEvaluationDatasetMetadata.DatasetKind.BLIND_DIAGNOSTIC)
            throw new BusinessException(ErrorCode.BAD_REQUEST, "盲测数据集只能用于指定样本诊断");
        if (diagnostics == null) return dataset.cases();
        if (!dataset.metadata().authorized()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "诊断数据集未经授权");
        }
        Map<String, LlmEvaluationDatasetLoader.EvaluationCase> indexed;
        try {
            indexed = dataset.cases().stream().collect(Collectors.toMap(
                LlmEvaluationDatasetLoader.EvaluationCase::caseId, Function.identity()));
        } catch (IllegalStateException ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "数据集包含重复样本 ID");
        }
        if (!indexed.keySet().containsAll(diagnostics.sampleIds())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "所选样本不属于当前受控数据集");
        }
        return diagnostics.sampleIds().stream().map(indexed::get).toList();
    }

    static boolean successful(LlmEvaluationObservation observation) {
        return !observation.parseFailed() && !observation.transportFailed()
            && observation.failureCategories().isBlank();
    }

    static Diagnostics update(Diagnostics value, String id, String status, String failure,
        LlmEvaluationObservation observation) {
        return update(value, id, status, failure, observation, new Trace());
    }

    static Diagnostics update(Diagnostics value, String id, String status, String failure,
        LlmEvaluationObservation observation, Trace trace) {
        if (value == null) return null;
        var snapshot = observation == null ? null : observation.costSnapshot();
        boolean evaluated = observation != null && "SUCCEEDED".equals(status) && successful(observation);
        SampleDiagnostic next = new SampleDiagnostic(id, status, failure,
            observation == null ? 0 : observation.totalTokens(),
            snapshot != null ? snapshot.estimatedAmount()
                : observation == null || observation.estimatedCost().signum() <= 0 ? null : observation.estimatedCost(),
            snapshot != null ? snapshot.usageSource()
                : observation != null && observation.totalTokens() > 0 ? "RECORDED_USAGE" : "UNKNOWN",
            snapshot != null ? snapshot.costSource()
                : observation != null && observation.estimatedCost().signum() > 0 ? "ESTIMATED" : "UNKNOWN",
            snapshot,
            evaluated && !trace.blind ? observation.expectedFinding() : null,
            evaluated ? observation.predictedFinding() : null,
            evaluated ? observation.ruleFindingCount() : null,
            evaluated ? observation.llmFindingCount() : null, trace.limits, evaluated ? trace.signals : null,
            evaluated ? trace.excludedModelCount : null, evaluated ? trace.retainedFinding : null,
            evaluated ? trace.modelLocationHit : null, evaluated ? trace.ruleLocationHit : null, trace.blind,
            evaluated ? trace.counts : null, trace.inputs, evaluated ? trace.removed : null);
        return replace(value, next);
    }

    static Diagnostics replace(Diagnostics value, SampleDiagnostic next) {
        return new Diagnostics(value.sampleIds(), value.samples().stream()
            .map(sample -> sample.sampleId().equals(next.sampleId()) ? next : sample).toList(), value.budgetStop(), value.promptVersion(), value.extendedChunkOutput());
    }

    static Diagnostics terminal(Diagnostics value, String status, String failure) {
        if (value == null || "QUEUED".equals(status) || "RUNNING".equals(status)) return value;
        return new Diagnostics(value.sampleIds(), value.samples().stream().map(sample -> {
            if (!"QUEUED".equals(sample.status()) && !"RUNNING".equals(sample.status())) return sample;
            boolean skipped = "QUEUED".equals(sample.status()) && "BUDGET_EXHAUSTED".equals(failure);
            return new SampleDiagnostic(sample.sampleId(), skipped ? "NOT_STARTED" : "CANCELLED".equals(status) ? "CANCELLED" : "FAILED",
                failure == null ? "RUN_INTERRUPTED" : failure, sample.totalTokens(), sample.estimatedCost(),
                "UNKNOWN", "UNKNOWN", sample.costSnapshot());
        }).toList(), value.budgetStop(), value.promptVersion(), value.extendedChunkOutput());
    }

    static String encode(ObjectMapper mapper, Diagnostics value) {
        if (value == null) return null;
        try { return mapper.writeValueAsString(value); }
        catch (Exception ex) { throw new IllegalStateException("诊断摘要编码失败", ex); }
    }

    static Diagnostics decode(ObjectMapper mapper, String value) {
        if (value == null) return null;
        try { return mapper.readValue(value, Diagnostics.class); }
        catch (Exception ex) { throw new IllegalStateException("诊断摘要读取失败", ex); }
    }
}
