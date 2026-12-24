package io.labs64.paymentgateway.psp.providers.paypal;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
import io.labs64.paymentgateway.psp.spi.PaymentWebhookContext;
import io.labs64.paymentgateway.psp.spi.PaymentWebhookResult;
import io.labs64.paymentgateway.psp.spi.ProviderCheckout;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutContext;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutUrls;
import io.labs64.paymentgateway.psp.spi.ProviderConfig;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.psp.spi.WebhookRequest;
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
    void missingApprovalLinkPreservesOrderIdForSafeRetry() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.includeLink = false;
            final PaymentContext original = context(id, Map.of());
            final PaymentContext first = new PaymentContext(original.payment(), original.transaction(), original.provider(),
                    original.request(), original.checkout(), null);
            final PaymentResult initial = api.provider().execute(first);

            assertThat(initial.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(initial.statusDetails().code()).isEqualTo("PROVIDER_RESPONSE_INVALID");
            assertThat(initial.pspData()).containsEntry("orderId", "ORDER-1");
            assertThat(initial.nextAction()).isNull();

            final PaymentContext retry = new PaymentContext(first.payment(),
                    new PaymentTransaction(id, PaymentTransactionStatus.PENDING, initial.pspData()),
                    first.provider(), first.request(), first.checkout(), null, true);
            final PaymentResult repeated = api.provider().execute(retry);

            assertThat(repeated.statusDetails().code()).isEqualTo("PROVIDER_RESPONSE_INVALID");
            assertThat(api.calls).containsExactly("POST /v2/checkout/orders", "GET /v2/checkout/orders/ORDER-1",
                    "GET /v2/checkout/orders/ORDER-1");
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
    void savesCreatedOrderIdWhenFollowingLookupFails() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.missing = true;
            final PaymentResult result = api.provider().execute(context(id, Map.of()));
            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.PENDING);
            assertThat(result.pspData()).containsEntry("orderId", "ORDER-1");
            assertThat(result.statusDetails().code()).isEqualTo("PROVIDER_UNAVAILABLE");
        }
    }

    @Test
    void lostCreateResponseRequiresReconciliationWithoutAnotherCreate() throws Exception {
        final UUID transactionId = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "COMPLETED";
            final PaypalPaymentProvider provider = api.provider();
            final PaymentContext contextWithoutResponse = context(transactionId, Map.of());

            assertThat(provider.execute(contextWithoutResponse).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            final PaymentContext resumed = new PaymentContext(contextWithoutResponse.payment(), contextWithoutResponse.transaction(),
                    contextWithoutResponse.provider(), contextWithoutResponse.request(), contextWithoutResponse.checkout(),
                    contextWithoutResponse.nextAction(), true);
            assertThatThrownBy(() -> provider.execute(resumed)).isInstanceOf(ProviderExecutionException.class)
                    .extracting(ex -> ((ProviderExecutionException) ex).failure())
                    .isEqualTo(ProviderExecutionFailure.RECONCILIATION_REQUIRED);
            assertThat(api.createKeys).containsExactly(transactionId.toString());
            assertThat(api.calls).containsExactly(
                    "POST /v2/checkout/orders", "GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void completedOrderIsNotCapturedAgain() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "COMPLETED";
            final PaymentContext original = context(id, Map.of("orderId", "ORDER-1"));
            final ProviderCheckoutContext callback = new ProviderCheckoutContext(original.payment(), original.transaction(),
                    original.provider(), original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            assertThat(api.provider().completeCheckout(callback).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void completedCaptureCanResolvePriorUncertaintyWithoutAnotherCapture() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "COMPLETED";
            final PaymentContext original = context(id, Map.of("orderId", "ORDER-1"));
            final PaymentTransaction uncertain = new PaymentTransaction(id, PaymentTransactionStatus.PENDING, Map.of("orderId", "ORDER-1"), true);
            final ProviderCheckoutContext callback = new ProviderCheckoutContext(original.payment(), uncertain, original.provider(),
                    original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            assertThat(api.provider().completeCheckout(callback).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void approvedWebhookReconcilesExistingCaptureWithoutAnotherCapture() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "COMPLETED";
            final ProviderConfig config = new ProviderConfig("paypal", Map.of("clientId", "test-client",
                    "clientSecret", "test-secret", "environment", "sandbox", "webhookId", "webhook"), null, null);
            final String body = """
                    {"id":"WH-1","event_type":"CHECKOUT.ORDER.APPROVED",
                    "resource":{"id":"ORDER-1","status":"APPROVED","purchase_units":[{"invoice_id":"%s"}]}}
                    """.formatted(id);
            final PaymentTransaction transaction = new PaymentTransaction(id, PaymentTransactionStatus.PENDING,
                    Map.of("orderId", "ORDER-1"));
            final WebhookRequest webhook = new WebhookRequest("paypal", body, Map.of(), Map.of());
            final PaymentWebhookResult result = api.webhookProvider().handleWebhook(
                    new PaymentWebhookContext(transaction, config, webhook));
            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void uncertainDeniedWebhookUsesCurrentCaptureState() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "COMPLETED";
            api.captureStatus = "DECLINED";
            final ProviderConfig config = new ProviderConfig("paypal", Map.of("clientId", "test-client",
                    "clientSecret", "test-secret", "environment", "sandbox", "webhookId", "webhook"), null, null);
            final String body = """
                    {"id":"WH-1","event_type":"PAYMENT.CAPTURE.DENIED",
                     "resource":{"id":"CAPTURE-1","status":"DECLINED","invoice_id":"%s",
                     "supplementary_data":{"related_ids":{"order_id":"ORDER-1"}}}}
                    """.formatted(id);
            final PaymentTransaction transaction = new PaymentTransaction(id, PaymentTransactionStatus.PENDING,
                    Map.of("orderId", "ORDER-1"), true);
            final WebhookRequest webhook = new WebhookRequest("paypal", body, Map.of(), Map.of());
            final PaymentWebhookResult result = api.webhookProvider().handleWebhook(
                    new PaymentWebhookContext(transaction, config, webhook));
            assertThat(result.status()).isEqualTo(PaymentTransactionStatus.FAILED);
            assertThat(result.reconciliationResolved()).isTrue();
            assertThat(result.pspData()).containsEntry("captureId", "CAPTURE-1");
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void concurrentCallbackAndWebhookUseSameCaptureIdempotencyKey() throws Exception {
        final UUID id = UUID.randomUUID();
        final ExecutorService workers = Executors.newFixedThreadPool(4);
        final ExecutorService callers = Executors.newFixedThreadPool(2);
        final CountDownLatch captures = new CountDownLatch(2);
        final List<String> captureKeys = new CopyOnWriteArrayList<>();
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/", exchange -> {
            final String path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            String body;
            if (path.equals("/v1/oauth2/token")) {
                body = "{\"access_token\":\"token\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
            } else if (path.endsWith("/capture")) {
                captureKeys.add(exchange.getRequestHeaders().getFirst("PayPal-Request-Id"));
                captures.countDown();
                try {
                    if (!captures.await(5, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                body = """
                        {"id":"ORDER-1","status":"COMPLETED","purchase_units":[{"payments":{"captures":[
                        {"id":"CAPTURE-1","status":"COMPLETED","amount":{"currency_code":"USD","value":"30.00"}}]}}]}
                        """;
            } else {
                body = "{\"id\":\"ORDER-1\",\"status\":\"APPROVED\",\"purchase_units\":[]}";
            }
            final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            final PaypalClientFactory factory = new PaypalClientFactory(new PaypalClientProperties(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort())));
            final PaypalPaymentProvider provider = new PaypalPaymentProvider(factory, (client, webhookId, request) -> { });
            final PaymentContext original = context(id, Map.of("orderId", "ORDER-1"));
            final ProviderCheckoutContext callback = new ProviderCheckoutContext(original.payment(), original.transaction(), CONFIG,
                    original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            final ProviderConfig webhookConfig = new ProviderConfig("paypal", Map.of("clientId", "test-client",
                    "clientSecret", "test-secret", "environment", "sandbox", "webhookId", "webhook"), null, null);
            final String payload = """
                    {"id":"WH-1","event_type":"CHECKOUT.ORDER.APPROVED",
                    "resource":{"id":"ORDER-1","status":"APPROVED","purchase_units":[{"invoice_id":"%s"}]}}
                    """.formatted(id);
            final WebhookRequest request = new WebhookRequest("paypal", payload, Map.of(), Map.of());
            final PaymentWebhookContext webhook = new PaymentWebhookContext(original.transaction(), webhookConfig, request);
            final Future<PaymentResult> callbackResult = callers.submit(() -> provider.completeCheckout(callback));
            final Future<PaymentWebhookResult> webhookResult = callers.submit(() -> provider.handleWebhook(webhook));
            assertThat(callbackResult.get(10, TimeUnit.SECONDS).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(webhookResult.get(10, TimeUnit.SECONDS).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(captureKeys).containsExactlyInAnyOrder(id.toString(), id.toString());
        } finally {
            server.stop(0);
            callers.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void captureErrorReadsCompletedOrderAndReturnsConfirmedCapture() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "APPROVED";
            api.completeAfterCaptureError = true;
            final PaymentContext original = context(id, Map.of("orderId", "ORDER-1"));
            final ProviderCheckoutContext callback = new ProviderCheckoutContext(original.payment(), original.transaction(),
                    original.provider(), original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            assertThat(api.provider().completeCheckout(callback).status()).isEqualTo(PaymentTransactionStatus.SUCCESS);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1", "POST /v2/checkout/orders/ORDER-1/capture",
                    "GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void captureErrorWithUnconfirmedOrderKeepsOutcomeUnknown() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "APPROVED";
            final PaymentContext original = context(id, Map.of("orderId", "ORDER-1"));
            final ProviderCheckoutContext callback = new ProviderCheckoutContext(original.payment(), original.transaction(),
                    original.provider(), original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            assertThatThrownBy(() -> api.provider().completeCheckout(callback))
                    .isInstanceOf(ProviderExecutionException.class)
                    .extracting(ex -> ((ProviderExecutionException) ex).failure())
                    .isEqualTo(ProviderExecutionFailure.RECONCILIATION_REQUIRED);
            final PaymentTransaction blocked = new PaymentTransaction(id, PaymentTransactionStatus.PENDING,
                    Map.of("orderId", "ORDER-1"), true);
            final ProviderCheckoutContext retry = new ProviderCheckoutContext(original.payment(), blocked, original.provider(),
                    original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            assertThatThrownBy(() -> api.provider().completeCheckout(retry))
                    .isInstanceOf(ProviderExecutionException.class)
                    .extracting(ex -> ((ProviderExecutionException) ex).failure())
                    .isEqualTo(ProviderExecutionFailure.RECONCILIATION_REQUIRED);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1", "POST /v2/checkout/orders/ORDER-1/capture",
                    "GET /v2/checkout/orders/ORDER-1", "GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void slowProviderReadTimesOutWithoutRetrying() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.delay = true;
            final PaypalPaymentProvider provider = new PaypalPaymentProvider(new PaypalClientFactory(new PaypalClientProperties(
                    URI.create("http://127.0.0.1:" + api.server.getAddress().getPort()), 1000, 100)));
            assertThatThrownBy(() -> provider.execute(context(id, Map.of("orderId", "ORDER-1"))))
                    .isInstanceOf(ProviderExecutionException.class);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    @Test
    void timedOutCreateRequiresReconciliation() throws Exception {
        final UUID id = UUID.randomUUID();
        try (final PaypalApi api = new PaypalApi()) {
            api.delay = true;
            final PaypalPaymentProvider provider = new PaypalPaymentProvider(new PaypalClientFactory(new PaypalClientProperties(
                    URI.create("http://127.0.0.1:" + api.server.getAddress().getPort()), 1000, 100)));
            assertThatThrownBy(() -> provider.execute(context(id, Map.of())))
                    .isInstanceOf(ProviderExecutionException.class)
                    .extracting(ex -> ((ProviderExecutionException) ex).failure())
                    .isEqualTo(ProviderExecutionFailure.RECONCILIATION_REQUIRED);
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

    @Test
    void earlyReturnDoesNotCaptureUnapprovedOrder() throws Exception {
        try (final PaypalApi api = new PaypalApi()) {
            api.status = "CREATED";
            final UUID id = UUID.randomUUID();
            final PaymentContext original = context(id, Map.of("orderId", "ORDER-1"));
            final ProviderCheckoutContext callback = new ProviderCheckoutContext(original.payment(), original.transaction(),
                    original.provider(), original.checkout().session(), Map.of("token", List.of("ORDER-1")));
            assertThatThrownBy(() -> api.provider().completeCheckout(callback))
                    .isInstanceOf(ProviderValidationException.class);
            assertThat(api.calls).containsExactly("GET /v2/checkout/orders/ORDER-1");
        }
    }

    private static final class PaypalApi implements AutoCloseable {
        private final HttpServer server;
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<String> createKeys = new CopyOnWriteArrayList<>();
        private volatile String status = "CREATED";
        private volatile boolean missing;
        private volatile boolean includeLink = true;
        private volatile boolean delay;
        private volatile boolean completeAfterCaptureError;
        private volatile String captureStatus = "COMPLETED";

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
                    if (delay) {
                        try { Thread.sleep(500); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    }
                    final boolean create = "POST".equals(method) && "/v2/checkout/orders".equals(path);
                    final boolean retrieve = "GET".equals(method) && "/v2/checkout/orders/ORDER-1".equals(path);
                    if (completeAfterCaptureError && "POST".equals(method) && path.endsWith("/capture")) {
                        status = "COMPLETED";
                    }
                    if (create) {
                        createKeys.add(exchange.getRequestHeaders().getFirst("PayPal-Request-Id"));
                    }

                    if (create) {
                        responseCode = 201;
                    } else if (retrieve && !missing) {
                        responseCode = 200;
                    } else {
                        responseCode = 404;
                    }
                    final String links = includeLink
                            ? "[{\"rel\":\"approve\",\"href\":\"https://psp.example/approve\",\"method\":\"GET\"}]" : "[]";
                    final String payments = "COMPLETED".equals(status)
                            ? "\"payments\":{\"captures\":[{\"id\":\"CAPTURE-1\",\"status\":\"" + captureStatus + "\",\"amount\":{\"currency_code\":\"USD\",\"value\":\"30.00\"}}]}"
                            : "";
                    body = responseCode == 404 ? "{\"name\":\"RESOURCE_NOT_FOUND\",\"message\":\"Order not found\"}" : """
                            {"id":"ORDER-1","status":"%s","links":%s,
                             "purchase_units":[{%s}]}
                            """.formatted(create ? "CREATED" : status, links, payments);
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

        private PaypalPaymentProvider webhookProvider() {
            return new PaypalPaymentProvider(new PaypalClientFactory(new PaypalClientProperties(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()))),
                    (client, webhookId, request) -> { });
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
