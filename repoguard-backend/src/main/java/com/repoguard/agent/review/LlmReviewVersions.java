package com.repoguard.agent.review;

public final class LlmReviewVersions {

    public static final String PROMPT = "review-prompt-v5";
    public static final String COMPACT_PROMPT = PROMPT + "-compact-v1";
    public static final String CONTEXT = "review-context-v2";
    public static final String SCHEMA = "review-schema-v2";
    public static final String VERIFIER = "finding-verifier-v2";

    private LlmReviewVersions() {
    }
}
