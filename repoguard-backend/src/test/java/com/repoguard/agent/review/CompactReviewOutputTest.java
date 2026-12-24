package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class CompactReviewOutputTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final LlmReviewResultParser parser = new LlmReviewResultParser(mapper, new LlmReviewJsonExtractor(),
        new LlmReviewSchemaRepairer(mapper), new LlmReviewFindingMapper(), new LlmReviewParseFailureSummarizer());

    @Test
    void compactResponseRetainsEvidenceAndDoesNotTurnAdviceIntoCode() throws Exception {
        var response = mapper.readTree("""
            {
              "schemaVersion": "review-schema-v2",
              "riskLevel": "MEDIUM",
              "findings": [
                {
                  "issueType": "STALE_RENDER",
                  "severity": "MEDIUM",
                  "confidence": "HIGH",
                  "filePath": "src/Chart.vue",
                  "lineNumber": 42,
                  "relatedFiles": [
                    "src/Chart.test.ts"
                  ],
                  "message": "卸载后仍会触发渲染",
                  "evidence": "原卸载钩子取消 idleId，新增的 reset() 只清空引用，队列仍调用 render()。",
                  "preconditions": "空闲回调已排队且组件在执行前卸载。",
                  "impact": "已销毁的图表会再次初始化。",
                  "recommendation": "在清空引用前取消 idleId。",
                  "fixExample": "",
                  "reviewDimension": "RELIABILITY",
                  "blockingCandidate": false
                }
              ]
            }
            """);
        var required = mapper.valueToTree(LlmStructuredOutputSchemas.review())
            .at("/properties/findings/items/required");
        var row = response.at("/findings/0");
        assertThat(required.isArray()).isTrue();
        assertThat(row.size()).isEqualTo(required.size());
        required.forEach(key -> assertThat(row.has(key.asText())).as(key.asText()).isTrue());

        var result = parser.parse(mapper.writeValueAsString(response));
        assertThat(result.riskLevel()).isEqualTo("MEDIUM");
        assertThat(result.findings()).hasSize(1);
        var finding = result.findings().getFirst();
        assertThat(finding.filePath()).isEqualTo("src/Chart.vue");
        assertThat(finding.lineNumber()).isEqualTo(42);
        assertThat(finding.relatedFiles()).containsExactly("src/Chart.test.ts");
        assertThat(finding.evidence()).isEqualTo(row.path("evidence").asText());
        assertThat(finding.preconditions()).isEqualTo(row.path("preconditions").asText());
        assertThat(finding.impact()).isEqualTo(row.path("impact").asText());
        assertThat(finding.recommendation()).isEqualTo(row.path("recommendation").asText());
        assertThat(finding.fixExample()).isEmpty();
        assertThat(finding.blockingCandidate()).isFalse();
    }

    @Test
    void distinguishesLegacyOmissionFromExplicitBlankAndRetainsRealSuggestions() {
        var root = mapper.createObjectNode();
        var row = root.putArray("findings").addObject().put("recommendation", "Cancel the callback");
        assertThat(example(root)).isEqualTo("Cancel the callback");
        row.put("fix_example", "   ");
        assertThat(example(root)).isEmpty();
        row.put("fix_example", "suggestion:cancel(id)");
        assertThat(example(root)).isEqualTo("suggestion:cancel(id)");
        row.put("fixExample", "");
        assertThat(example(root)).isEmpty();
        row.remove("fix_example");
        row.putNull("fixExample");
        assertThat(example(root)).isEmpty();
        row.put("fixExample", "suggestion:stop(id)");
        assertThat(example(root)).isEqualTo("suggestion:stop(id)");
    }

    private String example(ObjectNode root) {
        return parser.parse(root.toString()).findings().getFirst().fixExample();
    }
}
