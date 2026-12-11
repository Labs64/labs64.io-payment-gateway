package io.labs64.paymentgateway.psp.providers.paypal;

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

class PaypalPaymentProviderRetryTest {

    private static final ProviderConfig CONFIG = new ProviderConfig("paypal", Map.of(
            "clientId", "test-client", "clientSecret", "test-secret", "environment", "sandbox"), null, null);

    @Test
    void repeatedExecuteReadsExistingOrderAndDetectsCaptureAfterBrowserCancel() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            final PaypalPaymentProvider provider = api.provider();
            final PaymentContext context = context(transactionId, Map.of("orderId", "ORDER-1"));

            final PaymentResult pending = provider.execute(context);
            assertThat(pending.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(pending.nextAction().details()).containsEntry("url", "https://psp.example/approve");

            final PaymentResult cancelled = provider.cancelCheckout(new ProviderCheckoutContext(
                    context.payment(), context.transaction(), context.provider(), context.checkout().session(),
                    Map.of("token", List.of("ORDER-1"))));
            assertThat(cancelled.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(cancelled.pspData()).isEqualTo(context.transaction().pspData());

            api.status = "COMPLETED";
            final PaymentResult paid = provider.execute(context(transactionId, cancelled.pspData()));

            assertThat(paid.status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(paid.pspData()).containsEntry("captureId", "CAPTURE-1");
            assertThat(paid.nextAction()).isNull();
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1", "GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void approvedOrderWaitsForCaptureWithoutCreatingAnotherOrderOrCapturingAgain() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "APPROVED";

            final PaymentResult result = api.provider().execute(context(transactionId, Map.of("orderId", "ORDER-1")));

            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(result.statusDetails().code()).isEqualTo("PROCESSING");
            assertThat(result.nextAction()).isNull();
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void confirmedVoidFailsExistingOrderWithoutCreatingAnother() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "VOIDED";

            final PaymentResult result = api.provider().execute(context(transactionId, Map.of("orderId", "ORDER-1")));

            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.FAILED);
            assertThat(result.nextAction()).isNull();
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void savedApprovalActionCanBeUsedWhenExistingOpenOrderHasNoApprovalLink() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.includeLink = false;
            final PaymentContext context = context(transactionId, Map.of("orderId", "ORDER-1"));

            assertThat(api.provider().execute(context).nextAction()).isSameAs(context.nextAction());
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void missingStoredOrderDoesNotFallBackToCreatingAnother() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.missing = true;

            assertThatThrownBy(() -> api.provider().execute(context(transactionId, Map.of("orderId", "ORDER-1"))))
                    .isInstanceOf(ProviderExecutionException.class);

            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void lostCreateResponseIsRetriedWithSameKeyAndCurrentStateIsRead() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "COMPLETED";
            final PaypalPaymentProvider provider = api.provider();
            final PaymentContext contextWithoutResponse = context(transactionId, Map.of());

            assertThat(provider.execute(contextWithoutResponse).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(provider.execute(contextWithoutResponse).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);

            assertThat(api.createKeys).containsExactly(transactionId.toString(), transactionId.toString());
            assertThat(api.calls).containsExactly(
                    "POST /v2/checkout/orders", "GET /v2/checkout/orders/ORDER-1",
                    "POST /v2/checkout/orders", "GET /v2/checkout/orders/ORDER-1");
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

    private static final class PaypalApi implements AutoCloseable {
        private final HttpServer server;
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<String> createKeys = new CopyOnWriteArrayList<>();
        private volatile String status = "CREATED";
        private volatile boolean missing;
        private volatile boolean includeLink = true;

        private PaypalApi() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                final String method = exchange.getRequestMethod();
                final String path = exchange.getRequestURI().getPath();
                exchange.getRequestBody().readAllBytes();
                final String body;
                final int responseCode;

                if ("/v1/oauth2/token".equals(path)) {
                    body = "{\"access_token\":\"test-token\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
                    responseCode = 200;
                } else {
                    calls.add(method + " " + path);
                    final boolean create = "POST".equals(method) && "/v2/checkout/orders".equals(path);
                    final boolean retrieve = "GET".equals(method) && "/v2/checkout/orders/ORDER-1".equals(path);
                    if (create) {
                        createKeys.add(exchange.getRequestHeaders().getFirst("PayPal-Request-Id"));
                    }

                    responseCode = create ? 201 : retrieve && !missing ? 200 : 404;
                    final String links = includeLink
                            ? "[{\"rel\":\"approve\",\"href\":\"https://psp.example/approve\",\"method\":\"GET\"}]" : "[]";
                    body = responseCode == 404 ? "{\"name\":\"RESOURCE_NOT_FOUND\",\"message\":\"Order not found\"}" : """
                            {"id":"ORDER-1","status":"%s","links":%s,
                             "purchase_units":[{"payments":{"captures":[{"id":"CAPTURE-1","status":"COMPLETED",
                             "amount":{"currency_code":"USD","value":"30.00"}}]}}]}
                            """.formatted(create ? "CREATED" : status, links);
                }

                final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(responseCode, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
        }

        private PaypalPaymentProvider provider() {
            return new PaypalPaymentProvider(new PaypalClientFactory(new PaypalClientProperties(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()))));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
