package com.repoguard.agent.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.repoguard.agent.security.DatabaseRateLimitWindowStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

final class ConcurrentRateLimitProbe {
    private static final Path FILE = Path.of("target", "optimization-acceptance", "concurrent-limit.csv");
    private record Result(List<Long> durations, int accepted, int peak) {}

    static void exercise(List<ConfigurableApplicationContext> apps) throws Exception {
        Files.createDirectories(FILE.getParent());
        Files.writeString(FILE, "instances,clients,seconds,hot,requests,accepted,peak,p50Ns,p95Ns,p99Ns,maxNs,"
            + "poolNs,lockWaits,lockMs,deadlocks\n");
        for (int clients : List.of(10, 25, 50)) {
            int instances = clients <= 25 ? 2 : clients == 50 ? 3 : 4;
            run(apps.subList(0, instances), clients, clients <= 25 ? 30 : 60, clients == 10 || clients == 100);
        }
        var rounds = new ArrayList<Round>();
        for (int i = 0; i < 3; i++) rounds.add(run(apps, 100, 60, true));
        String summary = summary(rounds);
        System.out.println("LIMIT_MEDIAN " + summary);
        Files.writeString(FILE.resolveSibling("limit-median.txt"), summary);
        mixedWindows(apps);
    }

    record Round(long requests, long p95, long p99) {}

    static String summary(List<Round> rounds) {
        if (rounds.size() != 3) throw new IllegalArgumentException("three rounds required");
        long requests = rounds.stream().mapToLong(Round::requests).sorted().toArray()[1];
        long p95 = rounds.stream().mapToLong(Round::p95).sorted().toArray()[1];
        long p99 = rounds.stream().mapToLong(Round::p99).sorted().toArray()[1];
        boolean regression = requests < 40000 || p95 > 200_000_000 || p99 > 350_000_000;
        return "requests=" + requests + " p95Ns=" + p95 + " p99Ns=" + p99 + " review=" + regression;
    }

    private static void mixedWindows(List<ConfigurableApplicationContext> apps) throws Exception {
        var jdbc = apps.getFirst().getBean(JdbcTemplate.class);
        var stores = apps.stream().map(app -> app.getBean(DatabaseRateLimitWindowStore.class)).toList();
        String scope = "mixed-" + Long.toUnsignedString(System.nanoTime());
        long minute = System.currentTimeMillis() / 60000;
        long initial = deadlocks(jdbc);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (long window : List.of(minute, minute + 1)) {
                var tasks = new ArrayList<java.util.concurrent.Callable<Integer>>();
                for (int i = 0; i < 100; i++) {
                    int client = i;
                    tasks.add(() -> {
                        int allowed = 0;
                        // 5,000 distinct keys on one pool exceed the local queue cache.
                        for (int k = 0; k < 50; k++) {
                            if (stores.get((client + k) % stores.size()).tryAcquire(scope, "hot", window, 5)) allowed++;
                            assertThat(stores.getFirst().tryAcquire(scope, client + "-" + k, window, 1)).isTrue();
                        }
                        return allowed;
                    });
                }
                int allowed = 0;
                for (var result : executor.invokeAll(tasks, 120, TimeUnit.SECONDS)) allowed += result.get();
                assertThat(allowed).isEqualTo(5);
                assertThat(jdbc.queryForObject("select sum(request_count) from api_rate_limit_window "
                    + "where rate_limit_scope=? and window_epoch_minute=?", Long.class, scope, window)).isEqualTo(10000);
            }
            assertThat(deadlocks(jdbc)).isEqualTo(initial);
            System.out.println("LIMIT_MIXED windows=2 coldPerWindow=5000 hotPerWindow=5000");
        } finally {
            jdbc.update("delete from api_rate_limit_window where rate_limit_scope=?", scope);
        }
    }

    private static long deadlocks(JdbcTemplate jdbc) {
        var observer = jdbc;
        String password = System.getenv("REPOGUARD_MYSQL_DIAGNOSTICS_PASSWORD");
        if (password != null) {
            observer = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                System.getenv("SPRING_DATASOURCE_URL"), "root", password));
        }
        return observer.queryForObject("select count from information_schema.innodb_metrics "
            + "where name='lock_deadlocks' and status='enabled'", Long.class);
    }

    private static Round run(List<ConfigurableApplicationContext> apps, int clients, int seconds, boolean hot)
        throws Exception {
        var stores = apps.stream().map(a -> a.getBean(DatabaseRateLimitWindowStore.class)).toList();
        var jdbc = apps.getFirst().getBean(JdbcTemplate.class);
        var evidence = new RateLimitEvidence(jdbc, apps.stream().map(a -> a.getBean(MeterRegistry.class)).toList());
        String scope = "concurrent-" + Long.toUnsignedString(System.nanoTime());
        int instances = apps.size();
        long minute = System.currentTimeMillis() / 60000;
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(clients);
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var deadline = new AtomicLong();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<Result>>();
            for (int i = 0; i < clients; i++) {
                int id = i;
                tasks.add(executor.submit(() -> {
                    var durations = new ArrayList<Long>();
                    int accepted = 0;
                    int peak = 0;
                    ready.countDown();
                    if (!start.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    do {
                        var store = stores.get((id + durations.size()) % instances);
                        String key = hot ? "shared" : "client-" + id;
                        peak = Math.max(peak, active.incrementAndGet());
                        long begin = System.nanoTime();
                        try {
                            if (store.tryAcquire(scope, key, minute, 5)) accepted++;
                        } finally {
                            durations.add(System.nanoTime() - begin);
                            active.decrementAndGet();
                        }
                        Thread.sleep(20);
                    } while (System.nanoTime() < deadline.get());
                    return new Result(durations, accepted, peak);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            long initial = deadlocks(jdbc);
            var before = evidence.snapshot(instances, true);
            deadline.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
            start.countDown();
            var times = new ArrayList<Long>();
            int total = 0;
            int peak = 0;
            for (var task : tasks) {
                var result = task.get(seconds + 30, TimeUnit.SECONDS);
                total += result.accepted();
                peak = Math.max(peak, result.peak());
                times.addAll(result.durations());
            }
            var after = evidence.snapshot(instances, false);
            long failures = deadlocks(jdbc) - initial;
            times.sort(null);
            String row = instances + "," + clients + "," + seconds + "," + hot + "," + times.size() + ","
                + total + "," + peak + "," + percentile(times, 50) + "," + percentile(times, 95) + ","
                + percentile(times, 99) + "," + times.getLast() + "," + (after.pool() - before.pool()) + ","
                + (after.waits() - before.waits()) + "," + (after.waitMillis() - before.waitMillis()) + "," + failures;
            Files.writeString(FILE, row + "\n", StandardOpenOption.APPEND);
            System.out.println("LIMIT_CONCURRENCY " + row);
            assertThat(before.pool()).isNotNegative();
            assertThat(before.waits()).isNotNegative();
            assertThat(before.waitMillis()).isNotNegative();
            assertThat(failures).isZero();
            assertThat(peak).isGreaterThan(1);
            assertThat(total).isEqualTo(5 * (hot ? 1 : clients));
            assertThat(jdbc.queryForObject("select sum(request_count) from api_rate_limit_window where rate_limit_scope=?",
                Long.class, scope)).isEqualTo((long) times.size());
            return new Round(times.size(), percentile(times, 95), percentile(times, 99));
        } finally {
            jdbc.update("delete from api_rate_limit_window where rate_limit_scope=?", scope);
        }
    }

    static long percentile(List<Long> sorted, int percent) {
        return sorted.get((int) Math.ceil(sorted.size() * (percent / 100.0)) - 1);
    }
}
