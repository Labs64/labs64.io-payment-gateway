package io.labs64.paymentgateway.exception;

import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SafeExceptionDetailsTest {
    @Test
    void limitsCauseCyclesAndNeverIncludesMessages() {
        final Exception first = new Exception("secret-one");
        final Exception second = new Exception("secret-two", first);
        first.initCause(second);
        assertThat(SafeExceptionDetails.describe(first)).contains("causedBy=java.lang.Exception")
                .doesNotContain("secret-one", "secret-two");
        assertThat(SafeExceptionDetails.describe(null)).isEmpty();
    }

    @Test
    void boundsFramesAndCausesAndOmitsUntrustedLocations() {
        Throwable failure = new Exception("secret");
        for (int i = 0; i < 10; i++) {
            failure = new Exception("secret", failure);
        }
        failure.setStackTrace(IntStream.range(0, 25)
                .mapToObj(i -> new StackTraceElement("io.labs64.paymentgateway.Test", "method", "secret-file", i))
                .toArray(StackTraceElement[]::new));
        final String details = SafeExceptionDetails.describe(failure);
        assertThat(details).contains("Test.method:19").doesNotContain("Test.method:20", "secret");
        assertThat(details.split("causedBy=", -1)).hasSize(8);
    }
}
