package com.repoguard.agent.review.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.repoguard.agent.review.ReviewTaskSource;
import com.repoguard.agent.tenancy.TenantContext;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class WebhookClaimTest {
    @Test
    void sameCommitSharesOnlyWithinTenantRepositoryAndPullRequest() {
        try (var pool = Executors.newSingleThreadScheduledExecutor(); var _ = TenantContext.withTenant(7L)) {
            var gate = new ManualReviewCreationGate(new ManualReviewIdempotencyCoordinator(pool));
            var owner = gate.claim(key("demo", 1));
            assertThat(owner.owner()).isTrue();
            assertThat(gate.claim(key("demo", 1)).existingFuture()).isSameAs(owner.ownerFuture());
            assertThat(gate.claim(key("other", 1)).owner()).isTrue();
            assertThat(gate.claim(key("demo", 2)).owner()).isTrue();
            try (var _ = TenantContext.withTenant(8L)) {
                assertThat(gate.claim(key("demo", 1)).owner()).isTrue();
            }
        }
    }

    private String key(String repository, int pr) {
        return new ReviewTaskCreationAssembler.CreationCommand("org", repository, pr, "title", "a".repeat(40),
            "feature", ReviewTaskSource.GITHUB_WEBHOOK, null, null).idempotencyKey();
    }
}
