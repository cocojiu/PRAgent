package com.repoguard.agent.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionOperations;

class DatabaseRateLimitWindowStoreTest {

    @Test
    void interruptedWaitRejectsWithoutOpeningTransactionAndPreservesInterrupt() {
        var jdbc = mock(JdbcTemplate.class);
        var auth = new AuthProperties();
        auth.setTokenSecret("0123456789abcdef0123456789abcdef");
        var registry = new SimpleMeterRegistry();
        var store = new DatabaseRateLimitWindowStore(jdbc, auth, registry);
        Thread.currentThread().interrupt();
        try {
            assertThat(store.tryAcquire("auth-ip", "client", 42L, 1)).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verifyNoInteractions(jdbc);
        assertThat(registry.get("repoguard.security.shared_rate_limit.fail_closed")
            .tag("operation", "queue").counter().count()).isEqualTo(1);
    }

    @Test
    void recordsTimeoutWithoutBypassingDatabaseAndCountsEvictions() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var auth = new AuthProperties();
        auth.setTokenSecret("0123456789abcdef0123456789abcdef");
        var metrics = new SimpleMeterRegistry();
        var store = new DatabaseRateLimitWindowStore(jdbc, auth, metrics);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class)).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                return 1L;
            }
            return 2L;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> store.tryAcquire("auth-ip", "hot", 42, 1));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(store.tryAcquire("auth-ip", "hot", 42, 1)).isFalse();
                assertThat(metrics.get("repoguard.security.shared_rate_limit.queue.timeouts").counter().count()).isOne();
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).isTrue();
        }
        for (String phase : java.util.List.of("queue", "transaction_start", "read", "upsert")) {
            assertThat(metrics.get("repoguard.security.shared_rate_limit.phase.duration")
                .tag("phase", phase).timer().count()).isEqualTo(2);
        }
        for (int i = 0; i < 4500; i++) store.tryAcquire("auth-ip", "cold-" + i, 42, 1);
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
            assertThat(metrics.get("repoguard.security.shared_rate_limit.queue.evictions").counter().count()).isPositive());
    }

    @Test
    void queuesHotBucketBeforeJdbcWithoutBlockingOtherKeysOrMinutes() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuthProperties auth = new AuthProperties();
        auth.setTokenSecret("0123456789abcdef0123456789abcdef");
        var store = new DatabaseRateLimitWindowStore(jdbc, auth, new SimpleMeterRegistry());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class)).thenAnswer(invocation -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                entered.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return (long) call;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> store.tryAcquire("auth-ip", "hot", 42L, 1));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var started = new CountDownLatch(1);
                var second = executor.submit(() -> {
                    started.countDown();
                    return store.tryAcquire("auth-ip", "hot", 42L, 1);
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> second.get(100, TimeUnit.MILLISECONDS));
                assertThat(store.tryAcquire("auth-ip", "other", 42L, 10)).isTrue();
                assertThat(store.tryAcquire("auth-ip", "hot", 43L, 10)).isTrue();
                assertThat(calls.get()).isEqualTo(3);
                release.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(second.get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(calls.get()).isEqualTo(4);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void storesOnlyFixedLengthKeyDigestAndEnforcesReturnedGlobalCount() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuthProperties authProperties = new AuthProperties();
        authProperties.setTokenSecret("0123456789abcdef0123456789abcdef");
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DatabaseRateLimitWindowStore store = new DatabaseRateLimitWindowStore(
            jdbcTemplate,
            authProperties,
            meterRegistry
        );
        when(jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class)).thenReturn(3L);

        assertThat(store.tryAcquire("auth-ip", "login:203.0.113.10", 42L, 2)).isFalse();

        for (String phase : java.util.List.of("upsert", "read")) {
            assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.phase.duration")
                .tag("phase", phase).timer().count()).isEqualTo(1L);
        }
        verify(jdbcTemplate).update(
            argThat(sql -> sql.contains("INSERT INTO api_rate_limit_window")),
            eq("auth-ip"),
            argThat((byte[] digest) -> digest.length == 32
                && !new String(digest, StandardCharsets.UTF_8).contains("203.0.113.10")),
            eq(42L)
        );
        verify(jdbcTemplate, org.mockito.Mockito.never()).update(
            "DELETE FROM api_rate_limit_window WHERE window_epoch_minute < ?",
            40L
        );
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.acquire.duration")
            .tags("scope", "auth-ip", "outcome", "limited")
            .timer()
            .count()).isEqualTo(1L);
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.database.operation.duration")
            .tags("operation", "acquire", "outcome", "success")
            .timer()
            .count()).isEqualTo(1L);
    }

    @Test
    void rejectsInvalidScopeBeforeWriting() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuthProperties authProperties = new AuthProperties();
        authProperties.setTokenSecret("0123456789abcdef0123456789abcdef");
        DatabaseRateLimitWindowStore store = new DatabaseRateLimitWindowStore(
            jdbcTemplate,
            authProperties,
            new SimpleMeterRegistry()
        );

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            store.tryAcquire(" ", "client", 1L, 1)
        ).isInstanceOf(IllegalArgumentException.class);

        verify(jdbcTemplate, org.mockito.Mockito.never()).update(any(String.class), any(Object[].class));
    }

    @Test
    void rejectsFailClosedAndClassifiesLockTimeoutsWithoutHighCardinalityScopeTags() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuthProperties authProperties = new AuthProperties();
        authProperties.setTokenSecret("0123456789abcdef0123456789abcdef");
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DatabaseRateLimitWindowStore store = new DatabaseRateLimitWindowStore(
            jdbcTemplate,
            authProperties,
            meterRegistry
        );
        when(jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class)).thenThrow(
            new CannotAcquireLockException(
                "lock wait timed out",
                new SQLException("lock wait timed out", "41000", 1205)
            )
        );

        assertThat(store.tryAcquire("integration-dynamic-scope", "client", 42L, 10)).isFalse();

        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.acquire.duration")
            .tags("scope", "other", "outcome", "fail_closed")
            .timer()
            .count()).isEqualTo(1L);
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.database.operation.duration")
            .tags("operation", "acquire", "outcome", "failure")
            .timer()
            .count()).isEqualTo(1L);
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.database.failures")
            .tags("operation", "acquire", "reason", "lock_timeout")
            .counter()
            .count()).isEqualTo(1.0d);
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.fail_closed")
            .tags("scope", "other", "operation", "acquire")
            .counter()
            .count()).isEqualTo(1.0d);
    }

    @Test
    void acquisitionDoesNotRunCleanupEvenWhenDeletionWouldFail() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuthProperties authProperties = new AuthProperties();
        authProperties.setTokenSecret("0123456789abcdef0123456789abcdef");
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DatabaseRateLimitWindowStore store = new DatabaseRateLimitWindowStore(
            jdbcTemplate,
            authProperties,
            meterRegistry
        );
        when(jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class)).thenReturn(1L);
        when(jdbcTemplate.update(
            "DELETE FROM api_rate_limit_window WHERE window_epoch_minute < ?",
            40L
        )).thenThrow(new CannotAcquireLockException(
            "deadlock",
            new SQLException("deadlock", "40001", 1213)
        )).thenReturn(2);

        assertThat(store.tryAcquire("auth-ip", "client-a", 42L, 10)).isTrue();
        assertThat(store.tryAcquire("auth-ip", "client-b", 42L, 10)).isTrue();

        verify(jdbcTemplate, org.mockito.Mockito.never()).update(
            "DELETE FROM api_rate_limit_window WHERE window_epoch_minute < ?",
            40L
        );
        assertThat(meterRegistry.find("repoguard.security.shared_rate_limit.fail_closed").counter()).isNull();
    }

    @Test
    void rejectsFailClosedWhenTransactionCommitFails() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuthProperties authProperties = new AuthProperties();
        authProperties.setTokenSecret("0123456789abcdef0123456789abcdef");
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TransactionOperations transactionOperations = mock(TransactionOperations.class);
        DatabaseRateLimitWindowStore store = new DatabaseRateLimitWindowStore(
            jdbcTemplate,
            authProperties,
            meterRegistry,
            transactionOperations
        );
        when(transactionOperations.execute(any())).thenThrow(
            new TransactionSystemException("commit failed")
        );

        assertThat(store.tryAcquire("auth-ip", "client", 42L, 10)).isFalse();

        verifyNoInteractions(jdbcTemplate);
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.database.failures")
            .tags("operation", "transaction", "reason", "database_error")
            .counter()
            .count()).isEqualTo(1.0d);
        assertThat(meterRegistry.get("repoguard.security.shared_rate_limit.fail_closed")
            .tags("scope", "auth-ip", "operation", "transaction")
            .counter()
            .count()).isEqualTo(1.0d);
    }
}
