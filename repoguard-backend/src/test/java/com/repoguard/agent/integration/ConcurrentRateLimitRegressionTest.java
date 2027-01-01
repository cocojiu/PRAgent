package com.repoguard.agent.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.repoguard.agent.integration.ConcurrentRateLimitProbe.Round;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConcurrentRateLimitRegressionTest {
    @Test
    void toleratesOneOutlierAndFlagsRepeatedRegressions() {
        var target = new Round(40000, 200_000_000, 350_000_000);
        for (var slow : List.of(new Round(39999, 1, 1), new Round(50000, 200_000_001, 300_000_000),
                new Round(50000, 1, 350_000_001))) {
            assertThat(ConcurrentRateLimitProbe.summary(List.of(target, slow, target))).endsWith("review=false");
            assertThat(ConcurrentRateLimitProbe.summary(List.of(slow, target, slow))).endsWith("review=true");
        }
        assertThatThrownBy(() -> ConcurrentRateLimitProbe.summary(List.of(target)))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
