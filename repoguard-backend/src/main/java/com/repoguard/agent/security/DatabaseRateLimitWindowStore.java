package com.repoguard.agent.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.repoguard.agent.config.ApiRuntimeEnabled;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ApiRuntimeEnabled
@ConditionalOnProperty(name = "app.security.rate-limit-store", havingValue = "database")
public class DatabaseRateLimitWindowStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(DatabaseRateLimitWindowStore.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final byte[] KEY_DOMAIN = "repoguard:shared-rate-limit:v1\0"
        .getBytes(StandardCharsets.UTF_8);
    private static final String ACQUIRE_DURATION = "repoguard.security.shared_rate_limit.acquire.duration";
    private static final String DATABASE_DURATION =
        "repoguard.security.shared_rate_limit.database.operation.duration";
    private static final String DATABASE_FAILURES =
        "repoguard.security.shared_rate_limit.database.failures";
    private static final String FAIL_CLOSED = "repoguard.security.shared_rate_limit.fail_closed";

    private static final String PHASE_DURATION = "repoguard.security.shared_rate_limit.phase.duration";
    private final Timer upsertTimer;
    private final Timer readTimer;
    private final JdbcTemplate jdbcTemplate;
    private final MeterRegistry meterRegistry;
    private final TransactionOperations transactionOperations;
    private final SecretKeySpec keySecret;
    private final AtomicLong lastFailureLogMinute = new AtomicLong(Long.MIN_VALUE);
    private final Cache<Bucket, ReentrantLock> queues;
    private final Timer queueTimer;
    private final Timer transactionStartTimer;

    private record Bucket(ByteBuffer digest, long minute) {}

    @Autowired
    public DatabaseRateLimitWindowStore(
        JdbcTemplate jdbcTemplate,
        AuthProperties authProperties,
        MeterRegistry meterRegistry,
        PlatformTransactionManager transactionManager
    ) {
        this(jdbcTemplate, authProperties, meterRegistry,
            new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager must not be null")));
    }

    DatabaseRateLimitWindowStore(
        JdbcTemplate jdbcTemplate,
        AuthProperties authProperties,
        MeterRegistry meterRegistry
    ) {
        this(jdbcTemplate, authProperties, meterRegistry, TransactionOperations.withoutTransaction());
    }

    DatabaseRateLimitWindowStore(
        JdbcTemplate jdbcTemplate,
        AuthProperties authProperties,
        MeterRegistry meterRegistry,
        TransactionOperations transactionOperations
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.upsertTimer = meterRegistry.timer(PHASE_DURATION, "phase", "upsert");
        this.readTimer = meterRegistry.timer(PHASE_DURATION, "phase", "read");
        this.transactionOperations = Objects.requireNonNull(transactionOperations, "transactionOperations");
        this.queueTimer = meterRegistry.timer(PHASE_DURATION, "phase", "queue");
        this.transactionStartTimer = meterRegistry.timer(PHASE_DURATION, "phase", "transaction_start");
        var evictions = meterRegistry.counter("repoguard.security.shared_rate_limit.queue.evictions");
        this.queues = Caffeine.newBuilder().maximumSize(4096)
            .evictionListener((key, value, cause) -> evictions.increment()).build();
        String secret = Objects.requireNonNull(authProperties, "authProperties must not be null").getTokenSecret();
        this.keySecret = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM);
    }

    public boolean tryAcquire(String scope, String key, long windowEpochMinute, int limit) {
        if (limit <= 0) {
            return false;
        }
        String normalizedScope = requireScope(scope);
        byte[] bucketKey = bucketKey(normalizedScope, Objects.requireNonNull(key, "key must not be null"));
        String metricScope = metricScope(normalizedScope);
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "fail_closed";
        try {
            Long count = acquireCount(normalizedScope, bucketKey, windowEpochMinute);
            if (count == null) {
                throw new IllegalStateException("Shared rate-limit transaction returned no count");
            }
            boolean allowed = count <= limit;
            outcome = allowed ? "allowed" : "limited";
            return allowed;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            meterRegistry.counter(FAIL_CLOSED, "scope", metricScope, "operation", "queue").increment();
            return false;
        } catch (RuntimeException ex) {
            String operation = ex instanceof DatabaseOperationException ? "acquire" : "transaction";
            recordDatabaseFailure(metricScope, operation, ex);
            return false;
        } finally {
            sample.stop(Timer.builder(ACQUIRE_DURATION)
                .description("Shared database rate-limit acquisition latency")
                .tags("scope", metricScope, "outcome", outcome)
                .register(meterRegistry));
        }
    }

    private Long acquireCount(String scope, byte[] bucketKey, long minute) throws InterruptedException {
        // Never wait locally while an outer transaction may already hold database locks.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return incrementInTransaction(scope, bucketKey, minute);
        }
        var bucket = new Bucket(ByteBuffer.wrap(bucketKey).asReadOnlyBuffer(), minute);
        var queue = queues.get(bucket, ignored -> new ReentrantLock(true));
        boolean acquired = false;
        try {
            // On eviction or timeout, MySQL still enforces the global limit.
            Timer.Sample wait = Timer.start(meterRegistry);
            try {
                acquired = queue.tryLock(1, TimeUnit.SECONDS);
            } finally {
                wait.stop(queueTimer);
            }
            if (!acquired) meterRegistry.counter("repoguard.security.shared_rate_limit.queue.timeouts").increment();
            return incrementInTransaction(scope, bucketKey, minute);
        } finally {
            if (acquired) {
                queue.unlock();
            }
        }
    }

    private Long incrementInTransaction(String scope, byte[] bucketKey, long minute) {
        Timer.Sample start = Timer.start(meterRegistry);
        return transactionOperations.execute(status -> {
            start.stop(transactionStartTimer);
            return observeAcquire(scope, bucketKey, minute);
        });
    }

    private Long incrementAndRead(String scope, byte[] bucketKey, long windowEpochMinute) {
        upsertTimer.record(() -> jdbcTemplate.update(
            """
            INSERT INTO api_rate_limit_window (
                rate_limit_scope, bucket_key, window_epoch_minute, request_count, created_at, updated_at
            ) VALUES (?, ?, ?, LAST_INSERT_ID(1), CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            ON DUPLICATE KEY UPDATE
                request_count = LAST_INSERT_ID(request_count + 1),
                updated_at = CURRENT_TIMESTAMP
            """,
            scope,
            bucketKey,
            windowEpochMinute
        ));
        Long count = readTimer.record(() -> jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class));
        if (count == null) {
            throw new IllegalStateException("Shared rate-limit count query returned no value");
        }
        return count;
    }

    private Long observeAcquire(String scope, byte[] bucketKey, long minute) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "failure";
        try {
            Long result = incrementAndRead(scope, bucketKey, minute);
            outcome = "success";
            return result;
        } catch (RuntimeException ex) {
            throw new DatabaseOperationException(ex);
        } finally {
            sample.stop(Timer.builder(DATABASE_DURATION)
                .description("Shared rate-limit database operation latency, including lock waits")
                .tags("operation", "acquire", "outcome", outcome)
                .register(meterRegistry));
        }
    }

    private void recordDatabaseFailure(String metricScope, String operation, RuntimeException ex) {
        String reason = failureReason(ex);
        meterRegistry.counter(DATABASE_FAILURES, "operation", operation, "reason", reason).increment();
        meterRegistry.counter(FAIL_CLOSED, "scope", metricScope, "operation", operation).increment();
        long currentMinute = System.currentTimeMillis() / 60_000L;
        long previousMinute = lastFailureLogMinute.get();
        if (previousMinute != currentMinute && lastFailureLogMinute.compareAndSet(previousMinute, currentMinute)) {
            LOGGER.error("Shared rate-limit database operation failed; request rejected scope={} operation={} reason={}",
                metricScope, operation, reason, ex);
        }
    }

    private String failureReason(RuntimeException ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof SQLException sqlException) {
                if (sqlException.getErrorCode() == 1213 || "40001".equals(sqlException.getSQLState())) {
                    return "deadlock";
                }
                if (sqlException.getErrorCode() == 1205 || "41000".equals(sqlException.getSQLState())) {
                    return "lock_timeout";
                }
            }
            current = current.getCause();
        }
        return "database_error";
    }

    private String metricScope(String scope) {
        return switch (scope) {
            case "auth-ip", "auth-account-ip", "admin-api-key-ip",
                 "github-webhook-ip", "github-webhook-repository" -> scope;
            default -> "other";
        };
    }

    private String requireScope(String scope) {
        String normalized = Objects.requireNonNull(scope, "scope must not be null").trim();
        if (normalized.isEmpty() || normalized.length() > 64) {
            throw new IllegalArgumentException("scope length must be between 1 and 64 characters");
        }
        return normalized;
    }

    private byte[] bucketKey(String scope, String key) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(keySecret);
            mac.update(KEY_DOMAIN);
            mac.update(scope.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return mac.doFinal(key.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to derive shared rate-limit key", ex);
        }
    }

    private static final class DatabaseOperationException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private DatabaseOperationException(RuntimeException cause) {
            super("Shared rate-limit database operation failed: acquire", cause);
        }
    }
}
