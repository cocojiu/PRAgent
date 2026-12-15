package com.repoguard.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.external.ExternalCallException;
import org.junit.jupiter.api.Test;

class LlmChatCompletionResponseExtractorTest {

    private final LlmChatCompletionResponseExtractor extractor = new LlmChatCompletionResponseExtractor(
        new ObjectMapper()
    );

    @Test
    void rejectsTokenLimitedObjectsEvenIfThePartialContentLooksComplete() throws Exception {
        for (String response : new String[] {
            "{\"choices\":[{\"finish_reason\":\" MAX_TOKENS \",\"message\":{\"content\":\"{}\"}}]}",
            "{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"},\"output_text\":\"{}\"}"
        }) {
            assertThatThrownBy(() -> extractor.extract(response))
                .isInstanceOf(ExternalCallException.class)
                .hasMessageContaining("llm_response_truncated");
        }
        assertThat(extractor.extract("{\"status\":\"completed\",\"output_text\":\"ok\"}").content()).isEqualTo("ok");
    }

    @Test
    void truncationMetadataOnlyIncludesKnownReasons() throws Exception {
        var mapper = new ObjectMapper();
        assertThat(LlmChatCompletionResponseExtractor.truncationReason(mapper.readTree("""
            {"choices":[{"finish_reason":" MAX_TOKENS "}]}
            """))).isEqualTo("max_tokens");
        assertThat(LlmChatCompletionResponseExtractor.truncationReason(mapper.readTree("""
            {"choices":[{"finish_reason":"private response text"}]}
            """))).isNull();
        assertThat(LlmChatCompletionResponseExtractor.truncationReason(mapper.readTree("""
            {"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}
            """))).isEqualTo("max_output_tokens");
    }

    @Test
    void extractReadsChatCompletionContentAndUsage() throws Exception {
        LlmChatCompletionResponse response = extractor.extract("""
            {
              "choices": [{"message": {"content": "{\\"riskLevel\\":\\"LOW\\"}"}}],
              "usage": {
                "prompt_tokens": 12,
                "completion_tokens": 5,
                "total_tokens": 17
              }
            }
            """);

        assertThat(response.content()).contains("\"riskLevel\":\"LOW\"");
        assertThat(response.promptTokens()).isEqualTo(12);
        assertThat(response.completionTokens()).isEqualTo(5);
        assertThat(response.totalTokens()).isEqualTo(17);
    }

    @Test
    void extractFlattensTextContentParts() throws Exception {
        LlmChatCompletionResponse response = extractor.extract("""
            {"choices":[{"message":{"content":[
              {"type":"text","text":"first"},
              {"type":"text","text":"second"}
            ]}}]}
            """);

        assertThat(response.content()).isEqualTo("first\nsecond");
        assertThat(response.promptTokens()).isNull();
    }

    @Test
    void extractSerializesStructuredContentObject() throws Exception {
        LlmChatCompletionResponse response = extractor.extract("""
            {"choices":[{"message":{"content":{"riskLevel":"INFO","findings":[]}}}]}
            """);

        assertThat(response.content()).isEqualTo("{\"riskLevel\":\"INFO\",\"findings\":[]}");
    }

    @Test
    void extractSupportsLegacyTextAndOutputFields() throws Exception {
        assertThat(extractor.extract("{\"choices\":[{\"text\":\"legacy\"}]}").content()).isEqualTo("legacy");
        assertThat(extractor.extract("{\"output_text\":\"output\"}").content()).isEqualTo("output");
        assertThat(extractor.extract("{\"content\":\"direct\"}").content()).isEqualTo("direct");
    }

    @Test
    void extractRejectsEmptyResponse() {
        assertThatThrownBy(() -> extractor.extract((String) null))
            .isInstanceOf(Exception.class);
    }

    @Test
    void extractClassifiesTokenLimitedResponseAsTruncated() {
        assertThatThrownBy(() -> extractor.extract("{\"choices\":[{\"finish_reason\":\"length\"}]}"))
            .isInstanceOf(ExternalCallException.class)
            .hasMessageContaining("category=llm_response_truncated");
    }

    @Test
    void normalizesInclusiveCachedInputWithoutTreatingMissingAsZero() throws Exception {
        for (int cached : new int[] {0, 40, 100}) {
            var response = extractor.extract("{\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10,"
                + "\"total_tokens\":110,\"prompt_tokens_details\":{\"cached_tokens\":" + cached + "}}}");
            assertThat(response.promptTokens()).isEqualTo(100);
            assertThat(response.cachedInputTokens()).isEqualTo(cached);
            assertThat(response.usageSource()).isEqualTo("OPENAI_COMPATIBLE_CACHE_DETAILS");
        }
        var missing = extractor.extract("{\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}");
        assertThat(missing.cachedInputTokens()).isNull();
        assertThat(missing.usageSource()).isEqualTo("CACHE_USAGE_UNKNOWN");
        for (String cached : new String[] {"101", "-1", "1.5", "\"40\"", "2147483648"}) {
            var response = extractor.extract("{\"usage\":{\"prompt_tokens\":100,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":" + cached + "}}}");
            assertThat(response.cachedInputTokens()).isNull();
            assertThat(response.usageSource()).isEqualTo("INVALID_CACHE_DETAILS");
        }
        assertThat(extractor.extract("{}").usageSource()).isEqualTo("UNKNOWN");
    }
}
