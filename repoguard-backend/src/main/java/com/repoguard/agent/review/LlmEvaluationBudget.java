package com.repoguard.agent.review;

import com.repoguard.agent.dto.LlmEvaluationRunDto.BudgetStop;
import com.repoguard.agent.dto.LlmUsageCostSnapshot;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Shared hard budget for every provider call made by one evaluation run.
 *
 * <p>Each call reserves a conservative upper bound before any outbound request is sent. The
 * reservation is reconciled with provider usage only after a successful response, which keeps
 * concurrent chunk and verification calls inside the run-level token and cost limits.</p>
 */
public final class LlmEvaluationBudget {

    private static final long MESSAGE_OVERHEAD_TOKENS = 1_024L;
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);

    private final long maxTokens;
    private final BigDecimal maxCost;
    private long accountedTokens;
    private BudgetStop stop;
    private BigDecimal accountedCost = BigDecimal.ZERO;

    public LlmEvaluationBudget(long maxTokens, BigDecimal maxCost) {
        if (maxTokens < 1 || maxCost == null || maxCost.signum() < 0) {
            throw new IllegalArgumentException("evaluation budget limits are invalid");
        }
        this.maxTokens = maxTokens;
        this.maxCost = maxCost;
    }

    public synchronized Reservation reserve(
        String systemPrompt,
        String userPrompt,
        Integer maxOutputTokens,
        BigDecimal inputPricePerMillion,
        BigDecimal outputPricePerMillion
    ) {
        requireAvailable();
        if (inputPricePerMillion == null || outputPricePerMillion == null
            || inputPricePerMillion.signum() < 0 || outputPricePerMillion.signum() < 0) {
            throw stop("UNPRICED", accountedTokens, accountedCost);
        }
        long inputUpperBound = LlmUsageBudgetMath.add(
            utf8Length(systemPrompt),
            utf8Length(userPrompt),
            MESSAGE_OVERHEAD_TOKENS
        );
        long outputUpperBound = Math.max(0L, maxOutputTokens == null ? 0L : maxOutputTokens.longValue());
        long tokenUpperBound = LlmUsageBudgetMath.add(inputUpperBound, outputUpperBound);
        BigDecimal costUpperBound = estimateCost(
            inputUpperBound,
            outputUpperBound,
            inputPricePerMillion,
            outputPricePerMillion
        );
        long nextTokens = LlmUsageBudgetMath.add(accountedTokens, tokenUpperBound);
        BigDecimal nextCost = accountedCost.add(costUpperBound);
        if (nextTokens > maxTokens || nextCost.compareTo(maxCost) > 0) {
            throw stop("RESERVE", nextTokens, nextCost);
        }
        accountedTokens = nextTokens;
        accountedCost = nextCost;
        return new Reservation(this, tokenUpperBound, costUpperBound);
    }

    public synchronized long accountedTokens() {
        return accountedTokens;
    }

    public synchronized BudgetStop rejection() { return stop; }

    private BudgetExceededException stop(String phase, long tokens, BigDecimal cost) {
        if (stop == null) stop = new BudgetStop(phase, tokens, maxTokens, cost, maxCost);
        return new BudgetExceededException();
    }

    /** Remains exhausted even if a downstream fallback swallowed the original exception. */
    public synchronized void requireAvailable() {
        if (stop != null) {
            throw new BudgetExceededException();
        }
    }

    public synchronized BigDecimal accountedCost() {
        return accountedCost;
    }

    <T> T execute(
        String systemPrompt,
        String userPrompt,
        Integer maxOutputTokens,
        BigDecimal inputPricePerMillion,
        BigDecimal outputPricePerMillion,
        Supplier<T> request,
        Function<T, LlmCallResult> usageExtractor
    ) {
        try (Reservation reservation = reserve(
            systemPrompt,
            userPrompt,
            maxOutputTokens,
            inputPricePerMillion,
            outputPricePerMillion
        )) {
            T response;
            try {
                response = request.get();
            } catch (LlmUsageBudgetLedger.AdmissionDeniedException notSent) {
                reservation.releaseBeforeSend();
                throw notSent;
            }
            reservation.complete(usageExtractor.apply(response), inputPricePerMillion, outputPricePerMillion);
            return response;
        }
    }

    private synchronized void reconcile(long reservedTokens, BigDecimal reservedCost, LlmCallResult result,
        BigDecimal inputPricePerMillion, BigDecimal outputPricePerMillion) {
        Integer promptTokens = result.promptTokens(), completionTokens = result.completionTokens();
        long actualPromptTokens = Math.max(0L, promptTokens == null ? 0 : promptTokens);
        long actualCompletionTokens = Math.max(0L, completionTokens == null ? 0 : completionTokens);
        long reportedTotal = Math.max(0L, result.totalTokens() == null ? 0 : result.totalTokens());
        long actualTokens = Math.max(reportedTotal, LlmUsageBudgetMath.add(actualPromptTokens, actualCompletionTokens));
        BigDecimal actualCost = estimateCost(
            actualPromptTokens,
            actualCompletionTokens,
            inputPricePerMillion,
            outputPricePerMillion
        );
        if (promptTokens == null || completionTokens == null
            || promptTokens < 0 || completionTokens < 0
            || reportedTotal > LlmUsageBudgetMath.add(actualPromptTokens, actualCompletionTokens)) {
            // A total without a complete split cannot establish a billed amount. Keep the
            // reservation and price any reported excess at the more expensive token rate.
            BigDecimal worstCase = BigDecimal.valueOf(actualTokens)
                .multiply(nonNegative(inputPricePerMillion).max(nonNegative(outputPricePerMillion)))
                .divide(ONE_MILLION, MathContext.DECIMAL128);
            actualCost = reservedCost.max(worstCase);
            actualTokens = Math.max(reservedTokens, actualTokens);
        }
        accountedTokens = Math.max(0L, LlmUsageBudgetMath.add(accountedTokens - reservedTokens, actualTokens));
        accountedCost = accountedCost.subtract(reservedCost).add(actualCost).max(BigDecimal.ZERO);
        if (accountedTokens > maxTokens || accountedCost.compareTo(maxCost) > 0) {
            throw stop("RECONCILE", accountedTokens, accountedCost);
        }
    }

    private static BigDecimal estimateCost(
        long inputTokens,
        long outputTokens,
        BigDecimal inputPricePerMillion,
        BigDecimal outputPricePerMillion
    ) {
        BigDecimal inputPrice = nonNegative(inputPricePerMillion);
        BigDecimal outputPrice = nonNegative(outputPricePerMillion);
        return inputPrice.multiply(BigDecimal.valueOf(inputTokens), MathContext.DECIMAL128)
            .add(outputPrice.multiply(BigDecimal.valueOf(outputTokens), MathContext.DECIMAL128))
            .divide(ONE_MILLION, MathContext.DECIMAL128);
    }

    private static BigDecimal nonNegative(BigDecimal value) {
        return value == null || value.signum() < 0 ? BigDecimal.ZERO : value;
    }

    private static long utf8Length(String value) {
        return value == null ? 0L : value.getBytes(StandardCharsets.UTF_8).length;
    }

    public static final class Reservation implements AutoCloseable {
        private final LlmEvaluationBudget budget;
        private final long reservedTokens;
        private final BigDecimal reservedCost;
        private final AtomicBoolean completed = new AtomicBoolean();

        private Reservation(LlmEvaluationBudget budget, long reservedTokens, BigDecimal reservedCost) {
            this.budget = Objects.requireNonNull(budget, "budget");
            this.reservedTokens = reservedTokens;
            this.reservedCost = Objects.requireNonNull(reservedCost, "reservedCost");
        }

        public void complete(
            LlmCallResult result,
            BigDecimal inputPricePerMillion,
            BigDecimal outputPricePerMillion
        ) {
            Objects.requireNonNull(result, "result");
            if (!completed.compareAndSet(false, true)) {
                throw new IllegalStateException("evaluation budget reservation is already completed");
            }
            if (result.promptTokens() == null
                && result.completionTokens() == null
                && result.totalTokens() == null) {
                return;
            }
            budget.reconcile(reservedTokens, reservedCost, result, inputPricePerMillion, outputPricePerMillion);
        }

        private void releaseBeforeSend() {
            if (!completed.compareAndSet(false, true)) {
                throw new IllegalStateException("evaluation reservation is already completed");
            }
            synchronized (budget) {
                budget.accountedTokens -= reservedTokens;
                budget.accountedCost = budget.accountedCost.subtract(reservedCost);
            }
        }

        /** Unknown provider usage remains conservatively reserved when a call fails. */
        @Override
        public void close() {
            // Intentionally retain incomplete reservations.
        }
    }

    public static final class BudgetExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private transient LlmUsageCostSnapshot snapshot;
        private long tokens;
        void capture(long total, LlmUsageCostSnapshot value) { tokens = total; snapshot = value; }
        public long tokens() { return tokens; }
        public LlmUsageCostSnapshot snapshot() { return snapshot; }
    }
}
