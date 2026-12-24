package io.labs64.paymentgateway.exception;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.psp.spi.Payment;
import io.labs64.paymentgateway.psp.spi.ProviderConfig;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SensitiveToStringTest {
    @Test
    void directContainersDoNotPrintSensitiveValues() {
        final String secret = "secret@example.com";
        assertThat(PaymentEntity.builder().description(secret).billingInfo(Map.of("email", secret))
                .purchaseOrder(Map.of("name", secret)).extra(Map.of("value", secret)).build().toString())
                .doesNotContain(secret);
        assertThat(new ProviderConfig("stripe", Map.of("secret", secret), secret, secret).toString())
                .doesNotContain(secret);
        assertThat(new WebhookRequest("stripe", secret, Map.of("signature", List.of(secret)),
                Map.of("token", List.of(secret))).toString()).doesNotContain(secret);
        assertThat(new Payment(UUID.randomUUID(), null, secret, null, null, null, null, Map.of("x", secret)).toString())
                .doesNotContain(secret);
    }
}
