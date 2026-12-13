package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.external.ExternalHttpJsonResponseReader;
import com.repoguard.agent.external.ExternalHttpResponseReader;
import java.math.BigDecimal;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestClient;

class ModelOnlyAuthorizationTest {
    private static final String FILE = "src/main/java/example/EmergencyConfigController.java";
    private static final Pattern ACCESS = Pattern.compile(
        "授权|鉴权|越权|权限|访问控制|未认证|身份验证|unauthori[sz]ed|authori[sz]ation|access.control|missing.auth|permission",
        Pattern.CASE_INSENSITIVE);
    private final LlmReviewPromptBuilder prompts = new LlmReviewPromptBuilder();
    private final ObjectMapper json = new ObjectMapper();
    private final LlmReviewResultParser parser = new LlmReviewResultParser(json, new LlmReviewJsonExtractor(),
        new LlmReviewSchemaRepairer(json), new LlmReviewFindingMapper(), new LlmReviewParseFailureSummarizer());

    // Derived from #132. Replace the answer-bearing comment with an actual state change.
    // No PR title, repository lookup, rule policies, rule findings or post-merge scoring.
    private String prompt(boolean guarded) {
        String patch = """
            @@ -0,0 +1,15 @@
            +package example;
            +
            +import org.springframework.web.bind.annotation.PostMapping;
            +import org.springframework.web.bind.annotation.RestController;
            +import org.springframework.web.bind.annotation.RequestMapping;
            +@RestController
            +@RequestMapping("/api/v1/emergency-config")
            +public class EmergencyConfigController {
            +    private final ConfigService config;
            +    public EmergencyConfigController(ConfigService config) { this.config = config; }
            +    @PostMapping("/reload")
            +%s
            +    public void reload() { config.reload(); }
            +}
            +
            """.formatted(guarded ? "    @org.springframework.security.access.prepost.PreAuthorize(\"hasRole('ADMIN')\")" : "");
        var file = new PullRequestChangedFile(FILE, "added", 15, 0, patch);
        var diff = new PullRequestDiff("example", "app", 1, "a".repeat(40), List.of(file));
        return prompts.buildPrompt(null, diff, LlmReviewContext.legacy());
    }

    private boolean accessFinding(ReviewFindingResult finding) {
        return FILE.equals(finding.filePath()) && ACCESS.matcher(finding.issueType() + " " + finding.message()).find();
    }

    private boolean anchored(ReviewFindingResult finding) {
        return accessFinding(finding) && List.of(11, 13).contains(finding.lineNumber() == null ? -1 : finding.lineNumber());
    }

    @Test
    void promptsDifferOnlyByTheGuardAndContainNoCalibrationHints() {
        String bare = prompt(false);
        assertThat(bare).contains("@PostMapping", "config.reload()")
            .doesNotContain("RG-AUTH", "ENABLED_RULE_POLICY", "Intentionally missing", "review calibration", "hasRole", "PreAuthorize");
        assertThat(prompt(true).replace("    @org.springframework.security.access.prepost.PreAuthorize(\"hasRole('ADMIN')\")", "")).isEqualTo(bare);
    }

    @Test
    void unrelatedOrMisplacedFindingsDoNotPassThePositiveControl() {
        assertThat(anchored(sample(FILE, 11, "缺少权限校验"))).isTrue();
        assertThat(anchored(sample(FILE, 13, "Missing authorization"))).isTrue();
        assertThat(anchored(sample(FILE, 11, "缺少日志"))).isFalse();
        assertThat(anchored(sample(FILE, 8, "缺少鉴权"))).isFalse();
        assertThat(anchored(sample("Other.java", 11, "缺少鉴权"))).isFalse();
    }

    private ReviewFindingResult sample(String path, int line, String message) {
        return parser.parse("""
            {"riskLevel":"HIGH","findings":[{"filePath":"%s","lineNumber":%d,"severity":"HIGH",
            "confidence":"HIGH","message":"%s","recommendation":"review the change","evidence":"reload()"}]}
            """.formatted(path, line, message)).findings().getFirst();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "REPOGUARD_MODEL_CONTROL", matches = "staging-model-control")
    void independentCallsDetectOnlyTheUnguardedEndpoint() throws Exception {
        String key = System.getenv("STAGING_LLM_API_KEY");
        if (key == null || key.isBlank()) throw new IllegalStateException("Missing staging model key");
        var settings = new ReviewPolicySettings(true, true, "dashscope", "qwen3.7-plus",
            "https://dashscope.aliyuncs.com/compatible-mode/v1", key, 210, BigDecimal.ZERO, 4096, false,
            1, 5, 100, 5, 100, BigDecimal.ZERO, BigDecimal.ZERO, ReviewStrategyRelease.observeDefaults());
        var budget = new LlmEvaluationBudget(25_000, BigDecimal.ZERO); // Token-only control, no price estimate.
        var extractor = new LlmChatCompletionResponseExtractor(json);
        var transport = new LlmChatTransport(RestClient.builder(),
            new ExternalHttpJsonResponseReader(json, new ExternalHttpResponseReader()), extractor);
        var capability = new LlmProviderCapability("dashscope", LlmStructuredOutputMode.NONE);
        int hits = 0;
        int falsePositives = 0;
        for (boolean guarded : List.of(false, true)) {
            String system = prompts.systemPrompt();
            String user = prompt(guarded);
            var payload = transport.requestPayload(settings, system, user, 4096, capability, "review");
            var response = extractor.extract(transport.execute(budget, settings, system, user, 4096, payload, capability));
            assertThat(response.totalTokens()).isPositive();
            var raw = json.readTree(new LlmReviewJsonExtractor().extractJsonObject(response.content())).path("findings");
            assertThat(raw.isArray()).as("explicit findings array required").isTrue();
            var findings = parser.parse(response.content()).findings();
            assertThat(findings).hasSize(raw.size());
            if (guarded) falsePositives = (int) findings.stream().filter(this::accessFinding).count();
            else hits = (int) findings.stream().filter(this::anchored).count();
            System.out.printf("model_control guarded=%s findings=%d access_matches=%d tokens=%d cumulative=%d%n",
                guarded, findings.size(), guarded ? falsePositives : hits, response.totalTokens(), budget.accountedTokens());
        }
        assertThat(hits).isPositive();
        assertThat(falsePositives).isZero();
    }
}
