package com.repoguard.agent.messaging;

import com.repoguard.agent.concurrency.AsyncExecutorProperties;
import com.repoguard.agent.config.ApiRuntimeEnabled;
import com.repoguard.agent.config.RabbitReviewQueueProperties;
import com.repoguard.agent.review.LlmUsageMetricsCollector;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class RabbitRuntimeHealthProbe {

    private final RabbitTemplate rabbitTemplate;
    private final RabbitReviewQueueProperties properties;
    private final Executor executor;
    private final AsyncExecutorProperties asyncProperties;
    private record CachedStatus(String value, long untilMillis) { }
    private volatile CachedStatus cached;
    // Private and never cancelled by waiters: isDone tracks the supplier's actual completion.
    private CompletableFuture<Boolean> inFlightProbe;

    public RabbitRuntimeHealthProbe(RabbitTemplate rabbitTemplate, RabbitReviewQueueProperties properties) {
        this(rabbitTemplate, properties, Runnable::run, new AsyncExecutorProperties());
    }

    public static RabbitRuntimeHealthProbe forTesting(
        RabbitTemplate rabbitTemplate,
        RabbitReviewQueueProperties properties,
        Executor executor,
        AsyncExecutorProperties asyncProperties
    ) {
        return new RabbitRuntimeHealthProbe(rabbitTemplate, properties, executor, asyncProperties);
    }

    @Autowired
    RabbitRuntimeHealthProbe(
        RabbitTemplate rabbitTemplate,
        RabbitReviewQueueProperties properties,
        @Qualifier(RabbitHealthProbeExecutorConfig.RABBIT_HEALTH_EXECUTOR) Executor executor,
        AsyncExecutorProperties asyncProperties
    ) {
        this.rabbitTemplate = rabbitTemplate;
        this.properties = properties;
        this.executor = executor;
        this.asyncProperties = asyncProperties;
    }

    public String connectionStatus() {
        long now = System.currentTimeMillis();
        CachedStatus snapshot = cached;
        if (snapshot != null && now < snapshot.untilMillis()) {
            return snapshot.value();
        }
        try {
            CompletableFuture<Boolean> probe = currentProbe();
            Boolean open = probe.get(runtimeConnectionTimeoutMs(), TimeUnit.MILLISECONDS);
            return cache(Boolean.TRUE.equals(open) ? "CONNECTED" : "DISCONNECTED", false);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "UNKNOWN";
        } catch (ExecutionException | RuntimeException | TimeoutException ex) {
            return cache("UNKNOWN", true);
        }
    }

    private synchronized CompletableFuture<Boolean> currentProbe() {
        if (inFlightProbe == null || inFlightProbe.isDone()) {
            inFlightProbe = CompletableFuture.supplyAsync(
                () -> rabbitTemplate.execute(channel -> channel.isOpen()), executor);
        }
        return inFlightProbe;
    }

    record QueueSample(int consumers, int ready, int dead) { }

    QueueSample queues() {
        return rabbitTemplate.execute(channel -> {
            var review = channel.queueDeclarePassive(properties.getQueue());
            var dead = channel.queueDeclarePassive(properties.getDeadLetterQueue());
            return new QueueSample(review.getConsumerCount(), review.getMessageCount(), dead.getMessageCount());
        });
    }

    @Component
    @ApiRuntimeEnabled
    static class QueueSampler implements LlmUsageMetricsCollector.QueueSampler {
        private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QueueSampler.class);
        private final RabbitRuntimeHealthProbe probe;
        private final JdbcTemplate jdbc;
        private CompletableFuture<QueueSample> pending;

        QueueSampler(RabbitRuntimeHealthProbe probe, JdbcTemplate jdbc) {
            this.probe = probe;
            this.jdbc = jdbc;
        }

        @Override
        public void sample() {
            broker();
            try {
                LocalDateTime oldest = jdbc.query(connection -> {
                    var statement = connection.prepareStatement(
                        "select min(created_at) from review_task where status = 'QUEUED'");
                    statement.setQueryTimeout(2);
                    return statement;
                }, (org.springframework.jdbc.core.ResultSetExtractor<LocalDateTime>)
                    rows -> rows.next() ? rows.getObject(1, LocalDateTime.class) : null);
                emit("oldest", oldest == null ? 0 : Math.max(0, Duration.between(oldest, LocalDateTime.now()).toSeconds()));
            } catch (RuntimeException ex) {
                LOG.warn("Review task age unavailable category=store_unavailable");
            }
        }

        private void broker() {
            if (pending != null && !pending.isDone()) return;
            try {
                pending = CompletableFuture.supplyAsync(probe::queues, probe.executor);
                var sample = pending.get(probe.runtimeConnectionTimeoutMs(), TimeUnit.MILLISECONDS);
                emit("consumers", sample.consumers());
                emit("ready", sample.ready());
                emit("dead", sample.dead());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | RuntimeException | TimeoutException ex) {
                LOG.warn("Review queue telemetry unavailable category=broker_unavailable");
            }
        }

        private void emit(String dimension, long value) {
            LOG.info("operation=runtime_metric_snapshot metric=review_queue role=api dimension={} value={}", dimension, value);
        }
    }

    private String cache(String status, boolean failure) {
        long duration = failure
            ? asyncProperties.getRabbitHealthFailureBackoffMillis()
            : asyncProperties.getRabbitHealthCacheMillis();
        cached = new CachedStatus(status, System.currentTimeMillis() + Math.max(100, duration));
        return status;
    }

    private long runtimeConnectionTimeoutMs() {
        return Math.max(100, properties.getHealthCheckTimeoutMs());
    }
}
