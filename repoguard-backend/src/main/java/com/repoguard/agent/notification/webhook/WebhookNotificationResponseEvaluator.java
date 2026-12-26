package com.repoguard.agent.notification.webhook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.repoguard.agent.common.SensitiveTextSanitizer;
import com.repoguard.agent.external.ExternalHttpFailureDetail;
import com.repoguard.agent.notification.NotificationTextLimiter;
import com.repoguard.agent.notification.delivery.NotificationSendResult;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

@Component
class WebhookNotificationResponseEvaluator {

    private final ObjectMapper json;
    private static final int MAX_RESPONSE_LENGTH = 512;

    private final NotificationTextLimiter textLimiter;

    WebhookNotificationResponseEvaluator(NotificationTextLimiter textLimiter, ObjectMapper mapper) {
        this.json = mapper.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.textLimiter = Objects.requireNonNull(textLimiter, "textLimiter");
    }

    NotificationSendResult evaluate(Object response) {
        return evaluate("", response);
    }

    NotificationSendResult evaluate(String provider, Object response) {
        String raw = response == null ? "" : response.toString();
        boolean success = isSuccessResponse(provider, response, raw);
        String message = safeMessage(raw);
        return success ? NotificationSendResult.success(null, message) : NotificationSendResult.failed(null, message);
    }

    NotificationSendResult failure(RuntimeException ex) {
        if (ex instanceof RestClientResponseException responseException) {
            return NotificationSendResult.failed(null, safeMessage(httpFailureMessage(responseException)));
        }
        return NotificationSendResult.failed(null, safeMessage(ex.getMessage()));
    }

    private boolean isSuccessResponse(String provider, Object response, String raw) {
        if ("SLACK".equals(provider) && "ok".equalsIgnoreCase(raw.strip())) {
            return true;
        }
        try {
            JsonNode body = response instanceof String ? json.readTree(raw) : json.valueToTree(response);
            if (body == null || !body.isObject()) {
                return false;
            }
            boolean hasCode = false;
            for (String field : new String[] {"errcode", "code", "StatusCode"}) {
                if (!body.has(field)) {
                    continue;
                }
                JsonNode code = body.get(field);
                if (!"0".equals(code.asText())) {
                    return false;
                }
                hasCode |= "errcode".equals(field) || "FEISHU".equals(provider);
            }
            if ("SLACK".equals(provider) && body.has("ok")) {
                return body.path("ok").isBoolean() && body.path("ok").booleanValue();
            }
            return hasCode || "ok".equalsIgnoreCase(body.path("errmsg").asText());
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            return false;
        }
    }

    private String safeMessage(String value) {
        return textLimiter.limit(SensitiveTextSanitizer.sanitize(value), MAX_RESPONSE_LENGTH);
    }

    private String httpFailureMessage(RestClientResponseException ex) {
        return ExternalHttpFailureDetail.from(ex)
            .webhookMessage("Webhook HTTP request failed", ex.getStatusCode().value());
    }
}
