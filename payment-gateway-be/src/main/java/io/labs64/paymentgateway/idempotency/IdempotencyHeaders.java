package io.labs64.paymentgateway.idempotency;

import java.util.Set;
import java.util.List;
import java.util.Locale;

import org.springframework.http.HttpHeaders;

/** Only response representation headers belong to the stored operation. */
public final class IdempotencyHeaders {
    public static final String BODY_FORMAT = "X-Internal-Idempotency-Body-Format";
    public static final String TEXT_BODY = "text";
    public static final String BINARY_BODY = "binary";
    private static final Set<String> REPLAYABLE = Set.of(
            "content-type",
            "location",
            "cache-control"
        );

    private IdempotencyHeaders() { }

    public static HttpHeaders replayable(final HttpHeaders headers) {
        final HttpHeaders result = new HttpHeaders();

        headers.forEach((name, values) -> {
            if (REPLAYABLE.contains(name.toLowerCase(Locale.ROOT))) {
                result.put(name, List.copyOf(values));
            }
        });

        return result;
    }
}
