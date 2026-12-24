package io.labs64.paymentgateway.psp.providers.paypal;

import java.util.List;
import java.util.Map;

import io.labs64.paymentgateway.psp.spi.WebhookRejectedException;
import io.labs64.paymentgateway.psp.spi.WebhookRejectionReason;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaypalApiWebhookVerifierTest {
    private final PaypalApiWebhookVerifier verifier = new PaypalApiWebhookVerifier(
            new PaypalClientFactory(new PaypalClientProperties(null)));

    @Test
    void classifiesHttpFailures() {
        assertThat(PaypalApiWebhookVerifier.reasonForStatus(401)).isEqualTo(WebhookRejectionReason.VERIFICATION_AUTHENTICATION_FAILED);
        assertThat(PaypalApiWebhookVerifier.reasonForStatus(403)).isEqualTo(WebhookRejectionReason.VERIFICATION_AUTHENTICATION_FAILED);
        assertThat(PaypalApiWebhookVerifier.reasonForStatus(400)).isEqualTo(WebhookRejectionReason.VERIFICATION_REQUEST_REJECTED);
        assertThat(PaypalApiWebhookVerifier.reasonForStatus(429)).isEqualTo(WebhookRejectionReason.VERIFICATION_UNAVAILABLE);
        assertThat(PaypalApiWebhookVerifier.reasonForStatus(503)).isEqualTo(WebhookRejectionReason.VERIFICATION_UNAVAILABLE);
    }

    @Test
    void rejectsMissingHeadersAndInvalidPayloadBeforeCallingPaypal() {
        assertThatThrownBy(() -> verifier.verify(null, "id", new WebhookRequest("paypal", "{}", Map.of(), Map.of())))
                .isInstanceOfSatisfying(WebhookRejectedException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(WebhookRejectionReason.HEADER_MISSING));
        final Map<String, List<String>> headers = Map.of(
                "PAYPAL-AUTH-ALGO", List.of("a"), "PAYPAL-CERT-URL", List.of("a"),
                "PAYPAL-TRANSMISSION-ID", List.of("a"), "PAYPAL-TRANSMISSION-SIG", List.of("a"),
                "PAYPAL-TRANSMISSION-TIME", List.of("a"));
        assertThatThrownBy(() -> verifier.verify(null, "id", new WebhookRequest("paypal", "{", headers, Map.of())))
                .isInstanceOfSatisfying(WebhookRejectedException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(WebhookRejectionReason.PAYLOAD_INVALID));
    }
}
