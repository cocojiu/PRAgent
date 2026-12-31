package com.repoguard.agent.integration;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;

// Only fixed metric names and timings are exported. Global lock counters include other sessions.
record RateLimitEvidence(JdbcTemplate jdbc, List<MeterRegistry> registries) {
    private static final String PHASE = "repoguard.security.shared_rate_limit.phase.duration";
    private static final Path REPORT = Path.of("target", "optimization-acceptance", "rate-limit.csv");

    record Snapshot(long upsert, long read, long pool, long waits, long waitMillis) {}

    private long time(int instances, String name, String... tags) {
        long total = 0;
        for (MeterRegistry registry : registries.subList(0, instances)) {
            var timers = registry.find(name).tags(tags).timers();
            if (timers.isEmpty()) return -1;
            for (Timer timer : timers) total += (long) timer.totalTime(TimeUnit.NANOSECONDS);
        }
        return total;
    }

    Snapshot snapshot(int instances, boolean starting) {
        long pool = starting ? -1 : time(instances, "hikaricp.connections.acquire");
        var status = jdbc.queryForList(
            "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time')");
        long waits = -1;
        long waitMillis = -1;
        for (var row : status) {
            long value = Long.parseLong(row.get("Value").toString());
            if ("Innodb_row_lock_waits".equalsIgnoreCase(row.get("Variable_name").toString())) waits = value;
            else waitMillis = value;
        }
        return new Snapshot(time(instances, PHASE, "phase", "upsert"), time(instances, PHASE, "phase", "read"),
            starting ? time(instances, "hikaricp.connections.acquire") : pool, waits, waitMillis);
    }

    private static String change(long start, long end) {
        return start < 0 || end < start ? "NA" : Long.toString(end - start);
    }

    void record(int round, int instances, int rps, Snapshot before, List<Long> durations, long p95, long p99)
        throws java.io.IOException {
        var after = snapshot(instances, false);
        Files.createDirectories(REPORT.getParent());
        if (round == 1 && instances == 1 && rps == 5) {
            Files.writeString(REPORT, "round,instances,rps,p95Ns,p99Ns,maxNs,over100ms,upsertNs,readNs,"
                + "poolAcquireNs,globalLockWaits,globalLockMs\n");
        }
        String row = round + "," + instances + "," + rps + "," + p95 + "," + p99 + "," + durations.getLast()
            + "," + durations.stream().filter(n -> n > 100_000_000L).count() + ","
            + change(before.upsert, after.upsert) + "," + change(before.read, after.read) + ","
            + change(before.pool, after.pool) + "," + change(before.waits, after.waits) + ","
            + change(before.waitMillis, after.waitMillis);
        Files.writeString(REPORT, row + "\n", StandardOpenOption.APPEND);
        System.out.println("RATE_LIMIT_SAMPLE " + row);
    }
}
