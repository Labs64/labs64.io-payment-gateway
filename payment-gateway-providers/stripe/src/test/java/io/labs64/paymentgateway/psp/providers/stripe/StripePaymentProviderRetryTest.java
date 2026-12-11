package io.labs64.paymentgateway.psp.providers.stripe;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;
import io.labs64.paymentgateway.model.PurchaseOrder;
import io.labs64.paymentgateway.psp.spi.CheckoutSession;
import io.labs64.paymentgateway.psp.spi.Payment;
import io.labs64.paymentgateway.psp.spi.PaymentContext;
import io.labs64.paymentgateway.psp.spi.PaymentExecutionRequest;
import io.labs64.paymentgateway.psp.spi.PaymentNextAction;
import io.labs64.paymentgateway.psp.spi.PaymentNextActionType;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.PaymentTransaction;
import io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.spi.ProviderCheckout;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutContext;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutUrls;
import io.labs64.paymentgateway.psp.spi.ProviderConfig;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StripePaymentProviderRetryTest {

    private static final ProviderConfig CONFIG = new ProviderConfig("stripe",
            Map.of("secretKey", "sk_test_placeholder", "webhookSecret", "whsec_placeholder"), null, null);

    @Test
    void repeatedExecuteReadsExistingSessionAndDetectsPaymentAfterBrowserCancel() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final StripeApi api = new StripeApi(transactionId)) {
            final StripePaymentProvider provider = api.provider();
            final PaymentContext context = context(transactionId, Map.of("checkoutSessionId", "cs_existing"));

            final PaymentResult pending = provider.execute(context);
            assertThat(pending.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(pending.nextAction().details()).containsEntry("url", "https://psp.example/approve");

            final PaymentResult cancelled = provider.cancelCheckout(new ProviderCheckoutContext(
                    context.payment(), context.transaction(), context.provider(), context.checkout().session(), Map.of()));
            assertThat(cancelled.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(cancelled.pspData()).isEqualTo(context.transaction().pspData());
            assertThat(cancelled.nextAction().details()).containsEntry("url", "https://tenant.example/cancel");

            api.status = "complete";
            api.paymentStatus = "paid";
            final PaymentResult paid = provider.execute(context(transactionId, cancelled.pspData()));

            assertThat(paid.status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(paid.nextAction()).isNull();
            assertThat(api.calls).containsExactly(
                    "GET /v1/checkout/sessions/cs_existing", "GET /v1/checkout/sessions/cs_existing");
        }
    }

    @Test
    void executeUsesConfirmedExpiryToFailExistingSessionWithoutCreatingAnother() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final StripeApi api = new StripeApi(transactionId)) {
            api.status = "expired";

            final PaymentResult result = api.provider().execute(
                    context(transactionId, Map.of("checkoutSessionId", "cs_existing")));

            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.FAILED);
            assertThat(result.statusDetails().code()).isEqualTo("EXPIRED");
            assertThat(result.nextAction()).isNull();
            assertThat(api.calls).containsExactly("GET /v1/checkout/sessions/cs_existing");
        }
    }

    @Test
    void executeWaitsForProcessingPaymentWithoutReturningOldRedirect() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final StripeApi api = new StripeApi(transactionId)) {
            api.status = "complete";

            final PaymentResult result = api.provider().execute(
                    context(transactionId, Map.of("checkoutSessionId", "cs_existing")));

            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(result.statusDetails().code()).isEqualTo("PROCESSING");
            assertThat(result.nextAction()).isNull();
        }
    }

    @Test
    void missingStoredSessionDoesNotFallBackToCreatingAnother() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final StripeApi api = new StripeApi(transactionId)) {
            api.missing = true;

            assertThatThrownBy(() -> api.provider().execute(
                    context(transactionId, Map.of("checkoutSessionId", "cs_existing"))))
                    .isInstanceOf(ProviderExecutionException.class);

            assertThat(api.calls).containsExactly("GET /v1/checkout/sessions/cs_existing");
        }
    }

    @Test
    void lostCreateResponseIsRetriedWithSameKeyAndCurrentStateIsRead() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final StripeApi api = new StripeApi(transactionId)) {
            api.status = "complete";
            api.paymentStatus = "paid";
            final StripePaymentProvider provider = api.provider();
            final PaymentContext contextWithoutResponse = context(transactionId, Map.of());

            // Neither caller has a persisted PSP ID; POST replies replay the original unpaid state.
            assertThat(provider.execute(contextWithoutResponse).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(provider.execute(contextWithoutResponse).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);

            assertThat(api.createKeys).containsExactly(transactionId.toString(), transactionId.toString());
            assertThat(api.calls).containsExactly(
                    "POST /v1/checkout/sessions", "GET /v1/checkout/sessions/cs_existing",
                    "POST /v1/checkout/sessions", "GET /v1/checkout/sessions/cs_existing");
        }
    }

    private static PaymentContext context(final UUID transactionId, final Map<String, Object> data) {
        final Map<String, Object> payload = Map.of(
                "returnUrl", "https://tenant.example/return", "cancelUrl", "https://tenant.example/cancel");
        final PaymentNextAction action = new PaymentNextAction(
                PaymentNextActionType.REDIRECT, Map.of("url", "https://psp.example/approve"));

        return new PaymentContext(
                new Payment(UUID.randomUUID(), null, "Test payment", null,
                        new PurchaseOrder().currency("USD").grossAmount(3000L), null, null, null),
                new PaymentTransaction(transactionId, PaymentTransactionStatus.PENDING, data),
                CONFIG,
                new PaymentExecutionRequest(payload),
                new ProviderCheckout(new CheckoutSession(UUID.randomUUID(), payload, null, null),
                        new ProviderCheckoutUrls("https://gateway.example/return", "https://gateway.example/cancel")),
                action);
    }

    private static final class StripeApi implements AutoCloseable {
        private final HttpServer server;
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<String> createKeys = new CopyOnWriteArrayList<>();
        private volatile String status = "open";
        private volatile String paymentStatus = "unpaid";
        private volatile boolean missing;

        private StripeApi(final UUID transactionId) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                final String method = exchange.getRequestMethod();
                final String path = exchange.getRequestURI().getPath();
                calls.add(method + " " + path);
                exchange.getRequestBody().readAllBytes();

                final boolean create = "POST".equals(method) && "/v1/checkout/sessions".equals(path);
                final boolean retrieve = "GET".equals(method) && "/v1/checkout/sessions/cs_existing".equals(path);
                if (create) {
                    createKeys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                }

                final boolean found = create || (retrieve && !missing);
                final String body = found ? """
                        {"id":"cs_existing","object":"checkout.session","status":"%s",
                         "payment_status":"%s","url":"https://psp.example/approve",
                         "client_reference_id":"%s","metadata":{"paymentTransactionId":"%s"}}
                        """.formatted(create ? "open" : status, create ? "unpaid" : paymentStatus,
                                transactionId, transactionId)
                        : "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"No such session\"}}";
                final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(found ? 200 : 404, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
        }

        private StripePaymentProvider provider() {
            return new StripePaymentProvider(new StripeClientFactory(new StripeClientProperties(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()))));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
