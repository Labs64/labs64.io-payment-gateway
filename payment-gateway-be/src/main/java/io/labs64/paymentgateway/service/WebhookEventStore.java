package io.labs64.paymentgateway.service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Durable inbox; leases are held across provider calls without holding database locks. */
@Service
@RequiredArgsConstructor
public class WebhookEventStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    @Value("${payment-gateway.execution-lease-duration:PT5M}")
    private String leaseDuration = "PT5M";

    public record ClaimedEvent(UUID id, UUID token, UUID transactionId, WebhookRequest request, int attemptCount) {
        public ClaimedEvent(UUID id, UUID token, UUID transactionId, WebhookRequest request) {
            this(id, token, transactionId, request, 1);
        }
    }

    @Transactional
    public void enqueue(UUID transactionId, String eventId, WebhookRequest request) {
        final String json;

        try {
            final Map<String, List<String>> originalHeaders = request.headers() == null
                    ? Map.<String, List<String>>of() : request.headers();
            final Map<String, List<String>> headers = originalHeaders.entrySet().stream()
                    .filter(entry -> !Set.of("authorization", "proxy-authorization", "cookie", "set-cookie")
                            .contains(entry.getKey().toLowerCase(Locale.ROOT)))
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                            Map.Entry::getValue));
            json = mapper.writeValueAsString(new WebhookRequest(request.provider(), request.body(),
                    headers, request.queryParams()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize verified webhook", e);
        }

        int inserted = jdbc.update("""
                INSERT INTO webhook_event (id, payment_transaction_id, payment_provider_id, provider_event_id, request)
                SELECT ?, t.id, p.payment_provider_id, ?, ?
                FROM payment_transaction t JOIN payment p ON p.id = t.payment_id
                WHERE t.id = ?
                ON CONFLICT (payment_provider_id, provider_event_id) DO NOTHING
                """, UUID.randomUUID(), eventId, json, transactionId);

        if (inserted == 0) {
            Integer transactionCount = jdbc.queryForObject(
                    "SELECT count(*) FROM payment_transaction WHERE id = ?", Integer.class, transactionId);

            if (transactionCount == null || transactionCount == 0) {
                throw new IllegalStateException("Unable to persist verified webhook");
            }
        }
    }

    @Transactional
    public ClaimedEvent claim() {
        UUID token = UUID.randomUUID();
        List<ClaimedEvent> events = jdbc.query("""
                UPDATE webhook_event SET lease_token = ?, lease_expires_at = clock_timestamp() + (? * interval '1 millisecond'),
                    attempt_count = attempt_count + 1
                WHERE id = (SELECT id FROM webhook_event WHERE next_attempt_at <= clock_timestamp()
                    AND (lease_expires_at IS NULL OR lease_expires_at <= clock_timestamp())
                    ORDER BY next_attempt_at, created_at FOR UPDATE SKIP LOCKED LIMIT 1)
                RETURNING id, payment_transaction_id, request, attempt_count
                """, (rs, row) -> new ClaimedEvent(rs.getObject("id", UUID.class), token,
                    rs.getObject("payment_transaction_id", UUID.class), readRequest(rs.getString("request")),
                    rs.getInt("attempt_count")), token, Duration.parse(leaseDuration).toMillis());

        return events.isEmpty() ? null : events.get(0);
    }

    @Transactional
    public void retry(ClaimedEvent event, Duration delay) {
        jdbc.update("""
                UPDATE webhook_event SET lease_token = NULL, lease_expires_at = NULL,
                    next_attempt_at = clock_timestamp() + (? * interval '1 millisecond')
                WHERE id = ? AND lease_token = ?
                """, delay.toMillis(), event.id(), event.token());
    }

    @Transactional
    public void delete(ClaimedEvent event) {
        jdbc.update("DELETE FROM webhook_event WHERE id = ? AND lease_token = ?", event.id(), event.token());
    }

    private WebhookRequest readRequest(String value) {
        try {
            return mapper.readValue(value, WebhookRequest.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot deserialize verified webhook", e);
        }
    }
}
