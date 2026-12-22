package io.labs64.paymentgateway.service;

import java.util.Map;
import java.util.Optional;
import java.math.BigDecimal;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.labs64.paymentgateway.exception.ConflictException;
import io.labs64.paymentgateway.exception.IdempotencyConflictException;
import io.labs64.paymentgateway.exception.IdempotencyOutcomeUnknownException;
import io.labs64.paymentgateway.idempotency.IdempotencyContext;
import io.labs64.paymentgateway.idempotency.IdempotencyOperation;
import io.labs64.paymentgateway.idempotency.IdempotencyMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.labs64.paymentgateway.idempotency.IdempotencyResponse;
import io.labs64.paymentgateway.message.IdempotencyMessages;
import io.labs64.paymentgateway.repository.RedisIdempotencyRepository;
import io.labs64.paymentgateway.repository.RedisIdempotencyRepository.CompletionStatus;
import io.labs64.paymentgateway.repository.RedisIdempotencyRepository.StartResult;
import io.labs64.paymentgateway.repository.RedisIdempotencyRepository.StartStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IdempotencyServiceImplTest {

    @Mock
    private RedisIdempotencyRepository repository;

    @Mock
    private IdempotencyMessages msg;

    private IdempotencyServiceImpl service;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        service = new IdempotencyServiceImpl(repository, new ObjectMapper(), msg,
                new IdempotencyMetrics(meterRegistry));
    }

    @Test
    void startOrReplayCreatesProcessingRecordWhenKeyDoesNotExist() {
        when(repository.startOrReplay(any())).thenReturn(result(StartStatus.STARTED));

        assertThat(service.startOrReplay(context())).isEmpty();
    }

    @Test
    void startOrReplayReturnsCompletedCachedResponse() {
        when(repository.startOrReplay(any())).thenReturn(new StartResult(
                StartStatus.COMPLETED,
                "201",
                "{\"Location\":[\"/payments/123\"]}",
                "{\"id\":\"payment-1\"}"));

        final Optional<IdempotencyResponse> response = service.startOrReplay(context());

        assertThat(response).isPresent();
        assertThat(response.get().status()).isEqualTo(201);
        assertThat(response.get().headers().getFirst("Location")).isEqualTo("/payments/123");
        assertThat(response.get().body()).isEqualTo(Map.of("id", "payment-1"));
    }

    @Test
    void startOrReplayThrowsWhenRequestHashDiffers() {
        when(repository.startOrReplay(any())).thenReturn(result(StartStatus.CONFLICT));
        when(msg.requestHashConflict()).thenReturn("hash conflict");

        assertThatThrownBy(() -> service.startOrReplay(context()))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void startOrReplayThrowsWhenSameRequestIsStillProcessing() {
        when(repository.startOrReplay(any())).thenReturn(result(StartStatus.PROCESSING));
        when(msg.stillProcessing()).thenReturn("still processing");

        assertThatThrownBy(() -> service.startOrReplay(context()))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void startOrReplayRejectsAnUnknownPreviousOutcome() {
        when(repository.startOrReplay(any())).thenReturn(result(StartStatus.OUTCOME_UNKNOWN));

        assertThatThrownBy(() -> service.startOrReplay(context()))
                .isInstanceOf(IdempotencyOutcomeUnknownException.class);
        assertThat(meterRegistry.get("payment_gateway.idempotency.outcome_unknown").counter().count()).isEqualTo(1.0);
    }

    @Test
    void completeStoresResponse() {
        when(repository.complete(any(), anyInt(), anyString(), anyString()))
                .thenReturn(CompletionStatus.COMPLETED);

        final HttpHeaders headers = new HttpHeaders();
        headers.add("Location", "/payments/123");
        headers.add("X-Trace", "trace-1");
        headers.add("X-Trace", "trace-2");

        service.complete(context(), new IdempotencyResponse(201, headers, Map.of("id", "payment-1")));

        final ArgumentCaptor<String> headersJson = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> bodyJson = ArgumentCaptor.forClass(String.class);
        verify(repository).complete(any(), eq(201), headersJson.capture(), bodyJson.capture());

        when(repository.startOrReplay(any())).thenReturn(new StartResult(
                StartStatus.COMPLETED,
                "201",
                headersJson.getValue(),
                bodyJson.getValue()));

        final IdempotencyResponse replay = service.startOrReplay(context()).orElseThrow();
        assertThat(replay.status()).isEqualTo(201);
        assertThat(replay.headers().get("Location")).containsExactly("/payments/123");
        assertThat(replay.headers().get("X-Trace")).containsExactly("trace-1", "trace-2");
        assertThat(replay.body()).isEqualTo(Map.of("id", "payment-1"));
        assertThat(headersJson.getValue()).doesNotContain("\"empty\"");
    }

    @Test
    void replayKeepsDecimalPrecision() {
        final BigDecimal amount = new BigDecimal("123456789.12345678901234567890123456789");
        when(repository.startOrReplay(any())).thenReturn(new StartResult(StartStatus.COMPLETED,
                "200", "{}", "{\"amount\":123456789.12345678901234567890123456789}"));
        final Object replayedAmount = ((Map<?, ?>) service.startOrReplay(context()).orElseThrow().body()).get("amount");
        assertThat(replayedAmount).isEqualTo(amount);
    }

    @Test
    void completeDoesNotHideTheResponseWhenRedisLostTheRecord() {
        when(repository.complete(any(), anyInt(), anyString(), anyString()))
                .thenReturn(CompletionStatus.MISSING);
        service.complete(context(), response());
        assertThat(meterRegistry.get("payment_gateway.idempotency.record_lost").counter().count()).isEqualTo(1.0);
    }

    @Test
    void completeThrowsWhenRequestHashDiffers() {
        when(repository.complete(any(), anyInt(), anyString(), anyString()))
                .thenReturn(CompletionStatus.CONFLICT);
        when(msg.requestHashConflict()).thenReturn("hash conflict");

        assertThatThrownBy(() -> service.complete(context(), response()))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void completeRejectsStaleExecutionOwner() {
        when(repository.complete(any(), anyInt(), anyString(), anyString()))
                .thenReturn(CompletionStatus.STALE_OWNER);
        when(msg.stillProcessing()).thenReturn("stale owner");

        assertThatThrownBy(() -> service.complete(context(), response()))
                .isInstanceOf(ConflictException.class);
    }

    private static StartResult result(final StartStatus status) {
        return new StartResult(status, null, null, null);
    }

    private static IdempotencyResponse response() {
        return new IdempotencyResponse(200, new HttpHeaders(), null);
    }

    private static IdempotencyContext context() {
        return new IdempotencyContext(
                "tenant-a",
                "idk-1",
                "hash-1",
                "execution-1",
                new IdempotencyOperation("POST", "/api/v1/payments/{paymentId}/pay"));
    }
}
