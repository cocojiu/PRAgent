package com.repoguard.agent.review;

import java.util.List;

/** Parameterized boundary checks; severity is a simulated provider label. */
record ReplayScenarios(String id, String language, String path, String severity, String unsafe, String safe) {
    static final List<ReplayScenarios> ALL = List.of(
        new ReplayScenarios("java-0", "java", "Count.java", "LOW",
            "return %s < %d;", "return %s <= %d;"),
        new ReplayScenarios("java-1", "java", "Quota.java", "MEDIUM",
            "if (%s >= %d) reject();", "if (%s > %d) reject();"),
        new ReplayScenarios("typescript-2", "typescript", "guard.ts", "HIGH",
            "const allowed: boolean = %s >= %d;", "const allowed: boolean = %s <= %d;"),
        new ReplayScenarios("typescript-3", "typescript", "batch.ts", "LOW",
            "const accepted: number = Math.min(%s, %d - 1);", "const accepted: number = Math.min(%s, %d);"),
        new ReplayScenarios("javascript-4", "javascript", "validate.js", "MEDIUM",
            "if (%s === %d) fail();", "if (%s > %d) fail();"),
        new ReplayScenarios("javascript-5", "javascript", "limit.js", "HIGH",
            "const size = Math.max(%s, %d);", "const size = Math.min(%s, %d);"),
        new ReplayScenarios("python-6", "python", "validate.py", "LOW",
            "valid = %s < %d", "valid = %s <= %d"),
        new ReplayScenarios("python-7", "python", "batch.py", "MEDIUM",
            "size = max(%s, %d)", "size = min(%s, %d)"),
        new ReplayScenarios("python-8", "python", "queue.py", "HIGH",
            "if %s != %d: reject()", "if %s > %d: reject()"),
        new ReplayScenarios("sql-9", "sql", "prune.sql", "CRITICAL",
            "DELETE FROM queue WHERE %s <= %d;", "DELETE FROM queue WHERE %s > %d;"),
        new ReplayScenarios("sql-10", "sql", "report.sql", "LOW",
            "SELECT * FROM totals WHERE %s < %d;", "SELECT * FROM totals WHERE %s <= %d;"),
        new ReplayScenarios("sql-11", "sql", "schema.sql", "MEDIUM",
            "ALTER TABLE limits ADD CHECK (%s >= %d);", "ALTER TABLE limits ADD CHECK (%s <= %d);"),
        new ReplayScenarios("shell-12", "shell", "check.sh", "HIGH",
            "test $%s -ge %d || exit 1", "test $%s -le %d || exit 1"),
        new ReplayScenarios("docker-13", "docker", "Dockerfile", "MEDIUM",
            "RUN test $%s -lt %d", "RUN test $%s -le %d"),
        new ReplayScenarios("yaml-14", "yaml", "limits.yaml", "MEDIUM",
            "%s: {minimum: %d}", "%s: {maximum: %d}"),
        new ReplayScenarios("actions-15", "actions", ".github/workflows/validate.yml", "HIGH",
            "- run: test $%s -gt %d", "- run: test $%s -le %d")
    );
}
