package io.labs64.paymentgateway.psp.providers.stripe;

import java.net.URI;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Process-level Stripe SDK client settings owned by the Stripe provider.
 *
 * @param apiBaseUrl optional Stripe API endpoint override; absent means the SDK
 *                   default
 */
@ConfigurationProperties("payment-provider.stripe")
public record StripeClientProperties(URI apiBaseUrl, int connectTimeoutMs, int readTimeoutMs) {
    @ConstructorBinding
    public StripeClientProperties(URI apiBaseUrl, @DefaultValue("5000") int connectTimeoutMs,
            @DefaultValue("20000") int readTimeoutMs) {
        if (connectTimeoutMs <= 0 || connectTimeoutMs > 60000 || readTimeoutMs <= 0 || readTimeoutMs > 60000) {
            throw new IllegalArgumentException("Stripe timeouts must be between 1 and 60000 milliseconds.");
        }

        this.apiBaseUrl = apiBaseUrl;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    public StripeClientProperties(URI apiBaseUrl) {
        this(apiBaseUrl, 5000, 20000);
    }
}
