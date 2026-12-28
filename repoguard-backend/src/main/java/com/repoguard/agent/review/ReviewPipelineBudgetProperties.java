package com.repoguard.agent.review;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "repoguard.review.pipeline")
public class ReviewPipelineBudgetProperties {

    /**
     * Total wall-clock budget for one LLM review. Must stay below the RabbitMQ
     * consumer timeout, which must stay below
     * {@code app.rabbit.review.review-execution-timeout-ms}; see
     * ReviewTimeoutLayeringValidator.
     */
    private long budgetMs = 480000;
    private int maxTotalChunks = 64;
    private int maxInFlightChunks = 3;

    private boolean incrementalEnabled;
    private Map<String, Integer> rollout = Map.of();
    private Path permit;

    public void setIncrementalRollout(String value) {
        var scopes = new HashMap<String, Integer>();
        if (!value.isBlank()) {
            for (String entry : value.split(",", -1)) {
                String[] pair = entry.trim().toLowerCase(Locale.ROOT).split("=", -1);
                if (pair.length != 2 || !pair[0].matches("[1-9][0-9]*/[a-z0-9_-]+/[a-z0-9._-]+")
                    || !pair[1].matches("100|[1-9]?[0-9]") || scopes.put(pair[0], Integer.parseInt(pair[1])) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate incremental rollout scope");
                }
            }
        }
        rollout = Map.copyOf(scopes);
    }

    public void setIncrementalPermitFile(Path path) {
        if (!path.isAbsolute()) throw new IllegalArgumentException("Use an absolute permit path");
        permit = path;
    }

    boolean allows(Long tenant, PullRequestDiff diff) {
        if (!incrementalEnabled || tenant == null || diff.owner() == null || diff.repository() == null
            || diff.prNumber() == null || diff.owner().contains("/") || diff.repository().contains("/")) return false;
        String scope = (tenant + "/" + diff.owner() + "/" + diff.repository()).toLowerCase(Locale.ROOT);
        return Math.floorMod(31 * scope.hashCode() + diff.prNumber(), 100) < rollout.getOrDefault(scope, 0)
            && (permit == null || Files.isRegularFile(permit, LinkOption.NOFOLLOW_LINKS));
    }

    public boolean isIncrementalEnabled() { return incrementalEnabled; }
    public void setIncrementalEnabled(boolean enabled) { this.incrementalEnabled = enabled; }
    public long getBudgetMs() { return budgetMs; }
    public void setBudgetMs(long budgetMs) { this.budgetMs = budgetMs; }
    public int getMaxTotalChunks() { return maxTotalChunks; }
    public void setMaxTotalChunks(int maxTotalChunks) { this.maxTotalChunks = maxTotalChunks; }
    public int getMaxInFlightChunks() { return maxInFlightChunks; }
    public void setMaxInFlightChunks(int maxInFlightChunks) { this.maxInFlightChunks = maxInFlightChunks; }
}
