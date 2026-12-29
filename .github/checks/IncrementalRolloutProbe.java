package com.repoguard.agent.review;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;

/** Runs against the published application classes without starting any external clients. */
public final class IncrementalRolloutProbe {
    private static final String PREFIX = "repoguard.review.pipeline";

    public static void main(String[] args) throws Exception {
        var environment = new StandardEnvironment();
        var policy = Binder.get(environment).bind(PREFIX, ReviewPipelineBudgetProperties.class).get();
        int expected = Integer.parseInt(args[0]);
        Path permit = Path.of(environment.getRequiredProperty(PREFIX + ".incremental-permit-file"));
        if (!Files.isRegularFile(permit)) throw new AssertionError("Permit missing");
        if ("container".equals(args[1]) && !Files.getFileStore(permit.getParent()).isReadOnly()) {
            throw new AssertionError("Permit directory must be mounted read-only");
        }
        Set<Integer> members = new HashSet<>();
        for (int pr = 1; pr <= 100; pr++) {
            var diff = new PullRequestDiff("acme", "demo", pr, "a".repeat(40), List.of());
            boolean selected = policy.allows(7L, diff);
            if (selected) members.add(pr);
            if (policy.allows(8L, diff) || policy.allows(7L, new PullRequestDiff("acme", "other", pr, List.of()))
                || selected != policy.allows(7L, new PullRequestDiff("Acme", "Demo", pr, "b".repeat(40), List.of()))) {
                throw new AssertionError("Tenant, repository or revision mismatch");
            }
        }
        if (members.size() != expected) throw new AssertionError("Unexpected selection count " + members.size());
        System.out.println("SELECTED=" + members.size());
        for (int i = 0; i < 300 && Files.exists(permit); i++) Thread.sleep(100);
        if (Files.exists(permit)) throw new AssertionError("Permit still present");
        for (int pr = 1; pr <= 100; pr++) {
            if (policy.allows(7L, new PullRequestDiff("acme", "demo", pr, List.of()))) {
                throw new AssertionError("Reuse allowed after revocation");
            }
        }
        System.out.println("AFTER_REVOCATION=0");
    }
}
