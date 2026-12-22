package io.labs64.paymentgateway.config;

import java.util.List;
import java.time.Duration;

import io.labs64.paymentgateway.idempotency.IdempotencyInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class IdempotencyWebConfigTest {

    @Test
    void idempotencyRunsAfterAuthorizationInterceptors() {
        final var registry = new InspectableRegistry();
        final HandlerInterceptor tenantAndScopes = mock(HandlerInterceptor.class);
        final HandlerInterceptor resourceAuthorization = mock(HandlerInterceptor.class);
        final IdempotencyInterceptor idempotency = mock(IdempotencyInterceptor.class);
        registry.addInterceptor(resourceAuthorization).order(100);
        new IdempotencyWebConfig(idempotency).addInterceptors(registry);
        registry.addInterceptor(tenantAndScopes).order(0);

        assertThat(registry.interceptors()).containsExactly(tenantAndScopes, resourceAuthorization, idempotency);
    }

    @Test
    void refusesInvalidTimeoutAndRetentionConfiguration() {
        final PaymentGatewayProperties properties = new PaymentGatewayProperties();
        properties.getIdempotency().setProcessingTimeout(Duration.ZERO);
        assertThatThrownBy(properties::logConfiguration).isInstanceOf(IllegalArgumentException.class);
        properties.getIdempotency().setProcessingTimeout(Duration.ofMinutes(5));
        properties.getIdempotency().setRedisTtl(Duration.ofMinutes(1));
        assertThatThrownBy(properties::logConfiguration).isInstanceOf(IllegalArgumentException.class);
    }

    private static final class InspectableRegistry extends InterceptorRegistry {
        List<Object> interceptors() {
            return getInterceptors();
        }
    }
}
