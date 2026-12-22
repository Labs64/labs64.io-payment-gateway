package io.labs64.paymentgateway.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for the Payment Gateway module.
 * Binds to the {@code payment-gateway} prefix in application YAML.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "payment-gateway")
public class PaymentGatewayProperties {

    private static final Logger log = LoggerFactory.getLogger(PaymentGatewayProperties.class);

    private String publicBaseUrl = "http://localhost:8080/api/v1";
    private URI checkoutFallbackRedirectUrl = URI.create("/");
    private List<PaymentDefinition> paymentDefinitions = List.of();
    private RetryConfig retry = new RetryConfig();
    private RedisConfig redis = new RedisConfig();
    private IdempotencyConfig idempotency = new IdempotencyConfig();

    @PostConstruct
    void logConfiguration() {
        if (idempotency.getRedisTtl() == null || idempotency.getProcessingTimeout() == null
                || idempotency.getRedisTtl().toMillis() <= 0 || idempotency.getProcessingTimeout().toMillis() <= 0
                || idempotency.getRedisTtl().compareTo(idempotency.getProcessingTimeout()) < 0) {
            throw new IllegalArgumentException("Idempotency TTL and processing timeout must be positive, and TTL must not be shorter than the timeout.");
        }
        long enabledCount = paymentDefinitions.stream().filter(PaymentDefinition::isEnabled).count();
        log.info("Payment gateway config — paymentDefinitions: {} ({} enabled), retry.maxRetries: {}, "
                + "idempotency.redisTtl: {}, idempotency.processingTimeout: {}",
                paymentDefinitions.size(), enabledCount,
                retry.getMaxRetries(),
                idempotency.getRedisTtl(),
                idempotency.getProcessingTimeout());
    }

    @Getter
    @Setter
    public static class PaymentDefinition {
        private String provider;
        private boolean enabled;
        private String name;
        private String description;
        private boolean recurring;
        private List<String> supportedCurrencies = List.of();
        private List<String> supportedCountries = List.of();
    }

    @Getter
    @Setter
    public static class RetryConfig {
        private int maxRetries = 3;
        private int retryIntervalSeconds = 60;
        private double backoffMultiplier = 2.0;
    }

    @Getter
    @Setter
    public static class RedisConfig {
        private int distributedLockTtlSeconds = 30;
    }

    @Getter
    @Setter
    public static class IdempotencyConfig {
        private Duration redisTtl = Duration.ofHours(3);
        private Duration processingTimeout = Duration.ofMinutes(5);
    }
}
