package io.labs64.paymentgateway.repository;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class DuplicatePaymentSuccessOutboxRepositoryTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    @Test
    void unlimitedRetriesNeverReachTheLimit() {
        final DuplicatePaymentSuccessOutboxRepository repository = repository(-1);
        assertThat(repository.retryLimitReached(100)).isFalse();
    }

    @Test
    void zeroRetriesAllowsOnlyTheInitialAttempt() {
        final DuplicatePaymentSuccessOutboxRepository repository = repository(0);
        assertThat(repository.retryLimitReached(1)).isTrue();
    }

    @Test
    void retriesAreCountedAfterTheInitialAttempt() {
        final DuplicatePaymentSuccessOutboxRepository repository = repository(2);
        assertThat(repository.retryLimitReached(1)).isFalse();
        assertThat(repository.retryLimitReached(2)).isFalse();
        assertThat(repository.retryLimitReached(3)).isTrue();
    }

    @Test
    void rejectsRetryLimitsBelowMinusOne() {
        assertThatThrownBy(() -> repository(-2)).isInstanceOf(IllegalArgumentException.class);
    }

    private DuplicatePaymentSuccessOutboxRepository repository(final int maxRetries) {
        return new DuplicatePaymentSuccessOutboxRepository(jdbc, Duration.ofMinutes(5), maxRetries);
    }
}
