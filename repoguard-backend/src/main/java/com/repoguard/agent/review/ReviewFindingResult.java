package com.repoguard.agent.review;

import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.util.StringUtils;

public record ReviewFindingResult(
    String severity,
    String source,
    String ruleId,
    String filePath,
    Integer lineNumber,
    String message,
    String recommendation,
    String confidence,
    String evidence,
    String impact,
    String fixExample,
    boolean isBlocking,
    String reviewDimension,
    String enforcementMode,
    String policyReason,
    String issueType,
    String preconditions,
    List<String> relatedFiles,
    boolean blockingCandidate,
    String verificationStatus,
    FindingProvenance provenance
) {

    public ReviewFindingResult {
        issueType = StringUtils.hasText(issueType)
            ? issueType.trim()
            : StringUtils.hasText(ruleId) ? ruleId.trim() : "GENERAL";
        preconditions = preconditions == null ? "" : preconditions.trim();
        relatedFiles = relatedFiles == null
            ? List.of()
            : relatedFiles.stream().filter(StringUtils::hasText).map(String::trim).distinct().toList();
        verificationStatus = StringUtils.hasText(verificationStatus)
            ? verificationStatus.trim()
            : LlmVerificationStatus.NOT_REQUIRED.name();
        provenance = provenance == null
            ? FindingProvenance.legacy(source, ruleId, severity, confidence)
            : provenance;
    }

    public ReviewFindingResult(
        String severity, String source, String ruleId, String filePath, Integer lineNumber, String message,
        String recommendation, String confidence, String evidence, String impact, String fixExample,
        boolean isBlocking, String reviewDimension, String enforcementMode, String policyReason,
        String issueType, String preconditions, List<String> relatedFiles, boolean blockingCandidate,
        String verificationStatus
    ) {
        this(
            severity, source, ruleId, filePath, lineNumber, message, recommendation, confidence, evidence,
            impact, fixExample, isBlocking, reviewDimension, enforcementMode, policyReason, issueType,
            preconditions, relatedFiles, blockingCandidate, verificationStatus,
            FindingProvenance.legacy(source, ruleId, severity, confidence)
        );
    }

    public ReviewFindingResult(
        String severity, String source, String ruleId, String filePath, Integer lineNumber, String message,
        String recommendation, String confidence, String evidence, String impact, String fixExample,
        boolean isBlocking, String reviewDimension, String enforcementMode, String policyReason
    ) {
        this(
            severity, source, ruleId, filePath, lineNumber, message, recommendation, confidence, evidence,
            impact, fixExample, isBlocking, reviewDimension, enforcementMode, policyReason,
            StringUtils.hasText(ruleId) ? ruleId : "GENERAL", "", List.of(), false,
            LlmVerificationStatus.NOT_REQUIRED.name()
        );
    }

    public ReviewFindingResult(
        String severity, String source, String ruleId, String filePath, Integer lineNumber, String message,
        String recommendation, String confidence, String evidence, String impact, String fixExample,
        boolean isBlocking, String reviewDimension
    ) {
        this(
            severity, source, ruleId, filePath, lineNumber, message, recommendation, confidence, evidence,
            impact, fixExample, isBlocking, reviewDimension,
            isBlocking ? EnforcementMode.BLOCK.name() : EnforcementMode.COMMENT.name(), "legacy_finding"
        );
    }

    public ReviewFindingResult(
        String severity, String source, String ruleId, String filePath, Integer lineNumber, String message,
        String recommendation
    ) {
        this(
            severity, source, ruleId, filePath, lineNumber, message, recommendation, defaultConfidence(severity),
            "", "", recommendation, false, defaultReviewDimension(source, ruleId),
            EnforcementMode.COMMENT.name(), "default_non_blocking"
        );
    }

    private static String defaultConfidence(String severity) {
        if (severity == null) {
            return "LOW";
        }
        return switch (severity.toUpperCase()) {
            case "CRITICAL", "HIGH" -> "HIGH";
            case "MEDIUM" -> "MEDIUM";
            default -> "LOW";
        };
    }

    private static String defaultReviewDimension(String source, String ruleId) {
        if ("RULE".equalsIgnoreCase(source) && ruleId != null && !ruleId.isBlank()) {
            return "PROJECT_RULE";
        }
        if ("LLM".equalsIgnoreCase(source)) {
            return "LLM";
        }
        return source == null || source.isBlank() ? "UNKNOWN" : source;
    }

    /** Diagnostic metadata only. Never return free text or change the anchor used for scoring. */
    public record DiagnosticHint(String issue, String trigger, Integer line, Integer decisionLine, String matchReason) {
        private record Match(Integer line, String reason) { }
        private enum Topic {
            READINESS("readiness|not ready|就绪|探活|健康检查"),
            AUTH("authentication|认证|鉴权|登录失败"),
            EMPTY("zero.byte|empty file|零字节|空文件|大小为零"),
            COMPATIBILITY("unsupported|incompatible|不支持|不兼容|无效选项"),
            COMPARISON("checksum|hash mismatch|摘要|哈希|字节比较|校验和"),
            RACE("race condition|并发冲突|竞态"),
            TIMEOUT("timeout|timed out|超时"),
            NULL_VALUE("null pointer|空指针|空值"),
            RESTORE("restore|还原|恢复数据"),
            STARTUP("startup|initialization|初始化|启动期间"),
            STRICT_EXIT("set -e|errexit|非零退出|严格模式"),
            DECRYPT("decrypt|解密");

            final Pattern pattern;
            Topic(String expression) { pattern = Pattern.compile(expression); }
            static String classify(String text) {
                if (text == null || text.isBlank()) return null;
                String normalized = text.toLowerCase(Locale.ROOT);
                for (Topic topic : values()) {
                    if (topic.pattern.matcher(normalized).find()) return topic.name();
                }
                return null;
            }
        }

        public static DiagnosticHint from(ReviewFindingResult row, String patch) {
            if (!"LLM".equalsIgnoreCase(row.source())) return new DiagnosticHint(null, null, null, null, null);
            String issue = Topic.classify(row.issueType() + " " + row.message());
            String trigger = Topic.classify(row.preconditions());
            Integer anchor = row.lineNumber();
            if (anchor == null || anchor < 1 || patch == null || row.evidence() == null
                || "PRECHECK_REJECTED".equals(row.verificationStatus()) || "REJECTED".equals(row.verificationStatus())) {
                return new DiagnosticHint(issue, trigger, null, null, patch == null ? "NO_PATCH" : row.evidence() == null ? "NO_EVIDENCE" : null);
            }
            var lines = LlmReviewQualityScorer.diagnosticAdditions(patch);
            Match evidence = evidenceLine(anchor, row.evidence(), lines);
            Match comparison = evidence.line() != null && row.filePath() != null && row.filePath().endsWith(".sh")
                && "COMPARISON".equals(issue) ? decision(lines, evidence.line()) : new Match(null, evidence.reason());
            return new DiagnosticHint(issue, trigger, evidence.line(), comparison.line(), comparison.reason());
        }

        private static final Pattern ASSIGN = Pattern.compile("^([a-zA-Z_][a-zA-Z_0-9]*)=");
        private static final String OPERAND = "\"\\$\\{([a-zA-Z_][a-zA-Z_0-9]*)}\"";
        private static final Pattern COMPARE = Pattern.compile("^\\[\\[\\s+" + OPERAND
            + "\\s+(?:==|!=)\\s+" + OPERAND + "\\s+\\]\\](?:\\s+\\\\)?$");

        // Only suggest a comparison. A partial patch cannot establish runtime control flow.
        private static Match decision(Map<Integer, String> lines, int evidence) {
            var assignment = ASSIGN.matcher(lines.get(evidence).substring(1).strip());
            if (!assignment.find()) return new Match(null, "NOT_ASSIGNMENT");
            String variable = assignment.group(1);
            Integer result = null;
            for (var entry : lines.entrySet()) {
                String code = entry.getValue().substring(1).strip();
                if (entry.getKey() != evidence && code.startsWith(variable + "=")) return new Match(null, "REASSIGNED");
                if (entry.getKey() <= evidence) continue;
                var comparison = COMPARE.matcher(code);
                if (!comparison.matches() || comparison.group(1).equals(comparison.group(2))) continue;
                if (!variable.equals(comparison.group(1)) && !variable.equals(comparison.group(2))) continue;
                if (result != null) return new Match(null, "MULTIPLE_COMPARISONS");
                result = entry.getKey();
            }
            return new Match(result, result == null ? "NO_COMPARISON" : null);
        }

        private static Match evidenceLine(int anchor, String text, Map<Integer, String> lines) {
            String evidence = text.split(" \\| LLM quality score=", 2)[0];
            if (evidence.isBlank() || evidence.startsWith("LLM quality score=")) return new Match(null, "NO_EVIDENCE");
            if (!lines.containsKey(anchor)) return new Match(null, "NO_ADDITION");
            Integer match = null;
            for (var entry : lines.entrySet()) {
                int candidate = entry.getKey();
                long distance = Math.abs((long) candidate - anchor);
                if (distance > 2) continue;
                if (distance == 2) {
                    int first = Math.min(anchor, candidate);
                    if (!lines.get(first).stripTrailing().endsWith("\\")
                        || !lines.getOrDefault(first + 1, "").stripTrailing().endsWith("\\")) continue;
                }
                String code = entry.getValue().substring(1).strip();
                if (code.endsWith("\\")) code = code.substring(0, code.length() - 1).stripTrailing();
                if (code.length() < 8 || code.startsWith("#") || code.startsWith("//") || code.startsWith("/*")
                    || code.chars().noneMatch(Character::isLetterOrDigit) || !evidence.contains(code)) continue;
                if (match != null) return new Match(null, "MULTIPLE_QUOTES");
                match = entry.getKey();
            }
            return new Match(match, match == null ? "NO_QUOTE" : null);
        }
    }
}
