package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OptimisticRetryTest {

    @Test
    void backoffStaysInsideItsCap() {
        for (int attempt = 1; attempt < 300; attempt++) {
            for (int i = 0; i < 50; i++) {
                assertThat(OptimisticRetry.backoffMillis(attempt)).isBetween(0L, 25L);
            }
        }
    }
}
