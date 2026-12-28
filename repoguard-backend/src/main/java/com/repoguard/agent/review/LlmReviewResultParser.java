package com.repoguard.agent.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public class LlmReviewResultParser {

    private final ObjectMapper objectMapper;
    private final LlmReviewJsonExtractor jsonExtractor;
    private final LlmReviewSchemaRepairer schemaRepairer;
    private final LlmReviewFindingMapper findingMapper;
    private final LlmReviewParseFailureSummarizer failureSummarizer;

    public LlmReviewResultParser(
        ObjectMapper objectMapper,
        LlmReviewJsonExtractor jsonExtractor,
        LlmReviewSchemaRepairer schemaRepairer,
        LlmReviewFindingMapper findingMapper,
        LlmReviewParseFailureSummarizer failureSummarizer
    ) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.jsonExtractor = Objects.requireNonNull(jsonExtractor, "jsonExtractor");
        this.schemaRepairer = Objects.requireNonNull(schemaRepairer, "schemaRepairer");
        this.findingMapper = Objects.requireNonNull(findingMapper, "findingMapper");
        this.failureSummarizer = Objects.requireNonNull(failureSummarizer, "failureSummarizer");
    }

    public ReviewResult parse(String content) { return parse(content, null); }

    interface InputObserver {
        void input(String shape, int raw, int discarded);
        default void original(JsonNode root) { }
    }

    ReviewResult parse(String content, InputObserver listener) {
        try {
            JsonNode root = objectMapper.readTree(jsonExtractor.extractJsonObject(content));
            ObjectNode repairedRoot = schemaRepairer.repairAndValidateRoot(root);
            String riskLevel = repairedRoot.path("riskLevel").asText();
            var findings = findingMapper.mapFindings(repairedRoot.path("findings"));
            if (listener != null) {
                listener.original(root);
                JsonNode input = root.path("findings");
                String shape = input.isArray() ? (input.isEmpty() ? "EMPTY" : "ARRAY")
                    : input.isObject() ? "SINGLE" : input.isMissingNode() ? "MISSING" : input.isNull() ? "NULL" : "INVALID";
                int raw = input.isArray() ? input.size() : input.isObject() ? 1 : 0;
                listener.input(shape, raw, raw - findings.size());
            }
            return ReviewResult.completed(riskLevel, java.util.List.copyOf(findings));
        } catch (Exception ex) {
            if (listener != null) listener.input("FAILED", 0, 0);
            throw new IllegalStateException("Unable to parse LLM review result: " + failureSummarizer.summarize(content, ex), ex);
        }
    }
}
