package io.labs64.paymentgateway.service;

import io.labs64.paymentgateway.testsupport.LogCapture;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.labs64.paymentgateway.config.PaymentGatewayProperties;
import io.labs64.paymentgateway.entity.CheckoutSessionEntity;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentProviderEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.mapper.PaymentContextMapper;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.model.PurchaseOrder;
import io.labs64.paymentgateway.model.StatusDetails;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.CheckoutSession;
import io.labs64.paymentgateway.psp.spi.Payment;
import io.labs64.paymentgateway.psp.spi.PaymentNextAction;
import io.labs64.paymentgateway.psp.spi.PaymentNextActionType;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.PaymentTransaction;
import io.labs64.paymentgateway.psp.spi.PaymentType;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutContext;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutSupport;
import io.labs64.paymentgateway.psp.spi.ProviderConfig;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.repository.CheckoutSessionRepository;
import io.labs64.paymentgateway.repository.CorrelationTraceRepository;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProviderCheckoutServiceImplTest {

    private static final String TENANT_ID = "tenant-a";
    private static final String PROVIDER = "paypal";
    private static final URI FALLBACK_REDIRECT = URI.create("https://checkout.example/error");

    @Mock
    private CheckoutSessionRepository checkoutSessionRepository;

    @Mock
    private PaymentTransactionService transactionService;

    @Mock
    private PaymentContextMapper paymentContextMapper;

    @Mock
    private PaymentProviderRegistry providerRegistry;

    @Mock
    private PaymentGatewayProperties properties;

    @Mock
    private CheckoutCapableProvider provider;

    @Mock
    private PaymentTransactionRepository paymentTransactionRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private CorrelationTraceRepository correlationTraceRepository;

    private final TransactionBoundaryProbe transactions = new TransactionBoundaryProbe();
    private ProviderCheckoutServiceImpl service;

    @BeforeEach
    void setUpPersistenceBoundaries() {
        final ProviderCallbackPersistenceService persistence = transactions.proxy(new ProviderCallbackPersistenceService(
                checkoutSessionRepository, paymentTransactionRepository, correlationTraceRepository,
                paymentContextMapper, transactionService, paymentRepository));
        service = transactions.proxy(new ProviderCheckoutServiceImpl(persistence, providerRegistry, properties));

        Mockito.lenient().when(transactionService.applyResult(any(), any())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isTrue();
            return invocation.getArgument(0);
        });
        Mockito.lenient().when(transactionService.applyExecutionResult(any(), any(), any()))
                .thenAnswer(invocation -> new PaymentTransitionOutcome(invocation.getArgument(0), true));
        Mockito.lenient().when(paymentRepository.executionTime()).thenReturn(Instant.parse("2026-12-10T12:00:00Z"));
    }

    @Test
    void completeCapturesCheckoutAndRedirectsToReturnUrl() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        final PaymentResult result = new PaymentResult(
                PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS,
                Map.of("orderId", "paypal-order"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails("SUCCESS", "Captured"),
                redirect("https://checkout.example/return"));
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.completeCheckout(any())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isFalse();
            return result;
        });

        final URI redirect = service.complete(PROVIDER, session.getId(), Map.of("token", List.of("paypal-order")));

        assertThat(redirect).isEqualTo(expectedRedirect(session, "https://checkout.example/return"));
        verify(transactionService).applyExecutionResult(session.getPaymentTransaction(), result, 0L);
        assertThat(transactions.active()).isFalse();
        assertThat(transactions.commits()).isEqualTo(3);
    }

    @Test
    void cancelRedirectsWithoutOverwritingTransactionState() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        final PaymentResult result = new PaymentResult(
                PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                Map.of("orderId", "paypal-order"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails("CANCELLED", "Cancelled"),
                redirect("https://checkout.example/cancel"));
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.cancelCheckout(any())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isFalse();
            return result;
        });

        final URI redirect = service.cancel(PROVIDER, session.getId(), Map.of("token", List.of("paypal-order")));

        assertThat(redirect).isEqualTo(expectedRedirect(session, "https://checkout.example/cancel"));
        verify(transactionService, never()).applyExecutionResult(any(), any(), any());
        verify(transactionService, never()).recordProviderExecutionFailure(any(), any());
        assertThat(transactions.active()).isFalse();
        assertThat(transactions.commits()).isEqualTo(3);
    }

    @Test
    void completeKeepsTransactionPendingAndUsesFallbackRedirectWhenProviderOutcomeIsUnknown() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.completeCheckout(any()))
                .thenThrow(new ProviderExecutionException(
                        ProviderExecutionFailure.UNAVAILABLE,
                        "PayPal order capture failed."));
        when(properties.getCheckoutFallbackRedirectUrl()).thenReturn(FALLBACK_REDIRECT);
        when(transactionService.recordProviderExecutionFailure(
                session.getPaymentTransaction(),
                ProviderExecutionFailure.UNAVAILABLE))
                .thenReturn(session.getPaymentTransaction());

        final URI redirect;
        try (LogCapture logs = new LogCapture(ProviderCheckoutServiceImpl.class)) {
            redirect = service.complete(PROVIDER, session.getId(), Map.of("token", List.of("paypal-order")));
            assertThat(logs.output()).contains("UNAVAILABLE").doesNotContain("secret-value", "billing@example.com");
        }

        assertThat(redirect).isEqualTo(FALLBACK_REDIRECT);
        assertThat(transactions.active()).isFalse();
        assertThat(transactions.commits()).isEqualTo(3);
        assertThat(session.getPaymentTransaction().getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        assertThat(session.getPayment().getStatus()).isEqualTo(PaymentStatus.READY);
        verify(transactionService).recordProviderExecutionFailure(
                session.getPaymentTransaction(), ProviderExecutionFailure.UNAVAILABLE);
    }

    @Test
    void completeValidationFailureLeavesTransactionDetailsUnchanged() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        session.getPaymentTransaction().setStatusDetails(
                new StatusDetails().code("AWAITING_CUSTOMER").message("Waiting for customer."));
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.completeCheckout(any()))
                .thenThrow(new ProviderValidationException(
                        "PayPal checkout callback token does not match the stored order id."));

        when(properties.getCheckoutFallbackRedirectUrl()).thenReturn(FALLBACK_REDIRECT);
        final URI redirect = service.complete(PROVIDER, session.getId(), context.queryParams());

        assertThat(redirect).isEqualTo(FALLBACK_REDIRECT);
        assertThat(session.getPaymentTransaction().getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        assertThat(session.getPaymentTransaction().getStatusDetails()).isEqualTo(
                new StatusDetails().code("AWAITING_CUSTOMER").message("Waiting for customer."));
        assertThat(session.getPaymentTransaction().getPspData()).containsEntry("orderId", "paypal-order");
        verify(transactionService, never()).updateIfNonTerminal(any(), any(), any());
    }

    @Test
    void completeTerminalTransactionStillRedirectsWithoutUpdatingTransaction() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.SUCCESS);
        final ProviderCheckoutContext context = context(session);
        final PaymentResult result = new PaymentResult(
                PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS,
                Map.of("orderId", "paypal-order"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails("SUCCESS", "Captured"),
                redirect("https://checkout.example/return"));
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.completeCheckout(any())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isFalse();
            return result;
        });

        final URI redirect = service.complete(PROVIDER, session.getId(), context.queryParams());

        assertThat(redirect).isEqualTo(expectedRedirect(session, "https://checkout.example/return"));
        verify(transactionService).applyExecutionResult(session.getPaymentTransaction(), result, 0L);
        assertThat(transactions.active()).isFalse();
        assertThat(transactions.commits()).isEqualTo(3);
    }

    @Test
    void completionReloadsCurrentTransactionInsteadOfWritingThePreparedEntity() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        final PaymentTransactionEntity current = PaymentTransactionEntity.builder()
                .id(session.getPaymentTransactionId()).tenantId(TENANT_ID)
                .payment(session.getPayment()).status(PaymentTransactionStatus.SUCCESS).build();
        final PaymentResult result = new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS,
                Map.of("orderId", "paypal-order"), null, redirect("https://checkout.example/return"));
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(paymentTransactionRepository.findByIdAndTenantId(current.getId(), TENANT_ID))
                .thenReturn(Optional.of(current));
        when(provider.completeCheckout(any())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isFalse();
            return result;
        });

        final URI redirect = service.complete(PROVIDER, session.getId(), context.queryParams());

        assertThat(redirect).isEqualTo(expectedRedirect(session, "https://checkout.example/return"));
        verify(transactionService).applyExecutionResult(
                ArgumentMatchers.same(current), ArgumentMatchers.same(result), ArgumentMatchers.eq(0L));
        verify(transactionService, never()).applyExecutionResult(
                ArgumentMatchers.same(session.getPaymentTransaction()), ArgumentMatchers.same(result), ArgumentMatchers.any());
        assertThat(transactions.commits()).isEqualTo(3);
    }

    @Test
    void browserCancelCannotOverwriteProcessingStateOrNewProviderIdentifiers() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        session.getPaymentTransaction().setStatusDetails(new StatusDetails().code("PROCESSING"));
        final ProviderCheckoutContext context = context(session);
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.cancelCheckout(any())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isFalse();
            // A verified webhook completed after the read-only preparation phase.
            session.getPaymentTransaction().setPspData(Map.of("orderId", "paypal-order", "captureId", "capture-1"));
            return new PaymentResult(PROVIDER,
                    io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING, context.transaction().pspData(),
                    new io.labs64.paymentgateway.psp.spi.StatusDetails("CANCELLED", "Browser back"),
                    redirect("https://checkout.example/cancel"));
        });

        service.cancel(PROVIDER, session.getId(), context.queryParams());

        assertThat(session.getPaymentTransaction().getStatusDetails().getCode()).isEqualTo("PROCESSING");
        assertThat(session.getPaymentTransaction().getPspData()).containsEntry("captureId", "capture-1");
        verify(transactionService, never()).applyExecutionResult(any(), any(), any());
        assertThat(transactions.commits()).isEqualTo(3);
    }

    @Test
    void cancelStillAppliesDefinitiveProviderFailure() {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        final PaymentResult result = new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.FAILED,
                Map.of("orderId", "paypal-order", "status", "VOIDED"),
                new io.labs64.paymentgateway.psp.spi.StatusDetails("CANCELLED", "Provider confirmed void"),
                redirect("https://checkout.example/cancel"));
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        when(provider.cancelCheckout(any())).thenReturn(result);

        service.cancel(PROVIDER, session.getId(), context.queryParams());

        verify(transactionService).applyExecutionResult(session.getPaymentTransaction(), result, 0L);
        assertThat(transactions.commits()).isEqualTo(3);
    }

    @Test
    void unexpectedCompletionFailureReleasesLeaseAndPreservesUncertainty() {
        assertUnexpectedCheckoutFailure(false, false);
    }

    @Test
    void unexpectedCancellationFailureReleasesLeaseAndPreservesUncertainty() {
        assertUnexpectedCheckoutFailure(true, false);
    }

    @Test
    void persistenceFailureAfterCompletionReleasesLeaseAndPreservesUncertainty() {
        assertUnexpectedCheckoutFailure(false, true);
    }

    private void assertUnexpectedCheckoutFailure(final boolean cancel, final boolean finishFailure) {
        final CheckoutSessionEntity session = session(PaymentTransactionStatus.PENDING);
        final ProviderCheckoutContext context = context(session);
        when(checkoutSessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(provider);
        mapContext(session, context);
        final RuntimeException error = new IllegalStateException("unexpected failure");
        if (finishFailure) {
            final PaymentResult result = new PaymentResult(PROVIDER,
                    io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS,
                    Map.of("orderId", "paypal-order"), null, null);
            when(provider.completeCheckout(any())).thenReturn(result);
            when(transactionService.applyExecutionResult(any(), any(), any())).thenThrow(error);
        } else if (cancel) {
            when(provider.cancelCheckout(any())).thenThrow(error);
        } else {
            when(provider.completeCheckout(any())).thenThrow(error);
        }
        Assertions.assertThatThrownBy(() -> {
            if (cancel) {
                service.cancel(PROVIDER, session.getId(), context.queryParams());
            } else {
                service.complete(PROVIDER, session.getId(), context.queryParams());
            }
        }).isSameAs(error);
        assertThat(session.getPayment().getLeaseToken()).isNull();
        assertThat(session.getPayment().getLeaseExpiresAt()).isNull();
        assertThat(session.getPaymentTransaction().isProviderCallInProgress()).isTrue();
    }

    private void mapContext(final CheckoutSessionEntity session, final ProviderCheckoutContext context) {
        Mockito.lenient().when(paymentRepository.findByIdAndTenantIdForUpdate(session.getPaymentId(), TENANT_ID))
                .thenReturn(Optional.of(session.getPayment()));
        Mockito.lenient().when(paymentTransactionRepository.findByIdAndTenantIdForUpdate(
                session.getPaymentTransactionId(), TENANT_ID)).thenReturn(Optional.of(session.getPaymentTransaction()));
        when(paymentContextMapper.toPayment(session.getPayment())).thenAnswer(invocation -> {
            assertThat(transactions.active()).isTrue();
            return context.payment();
        });
        Mockito.lenient().when(paymentTransactionRepository.findByIdAndTenantId(
                session.getPaymentTransactionId(), TENANT_ID)).thenReturn(Optional.of(session.getPaymentTransaction()));
        when(paymentContextMapper.toPaymentTransaction(session.getPaymentTransaction())).thenReturn(context.transaction());
        when(paymentContextMapper.toProviderConfig(session.getPayment().getPaymentProvider())).thenReturn(context.provider());
        when(paymentContextMapper.toCheckoutSession(session)).thenReturn(context.checkoutSession());
    }

    private static ProviderCheckoutContext context(final CheckoutSessionEntity session) {
        return new ProviderCheckoutContext(
                new Payment(
                        session.getPaymentId(),
                        PaymentType.valueOf(
                                session.getPayment().getType().name()),
                        session.getPayment().getDescription(),
                        null,
                        new PurchaseOrder().currency("USD").grossAmount(3000L),
                        null,
                        null,
                        null),
                new PaymentTransaction(
                        session.getPaymentTransactionId(),
                        io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.valueOf(
                                session.getPaymentTransaction().getStatus().name()),
                        session.getPaymentTransaction().getPspData()),
                new ProviderConfig(PROVIDER, Map.of("clientId", "client-id"), "PayPal", null),
                new CheckoutSession(session.getId(), session.getPayload(), null, null),
                Map.of("token", List.of("paypal-order")));
    }

    private static PaymentNextAction redirect(final String url) {
        return new PaymentNextAction(PaymentNextActionType.REDIRECT, Map.of("url", url));
    }

    private static URI expectedRedirect(final CheckoutSessionEntity session, final String url) {
        return URI.create(url
                + "?sessionId=" + session.getId());
    }

    private static CheckoutSessionEntity session(final PaymentTransactionStatus transactionStatus) {
        final PaymentProviderEntity paymentProvider = PaymentProviderEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .provider(PROVIDER)
                .active(true)
                .name("PayPal")
                .config(Map.of())
                .build();
        final PaymentEntity payment = PaymentEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .status(PaymentStatus.READY)
                .purchaseOrder(Map.of("currency", "USD", "grossAmount", 1000))
                .build();
        payment.setPaymentProvider(paymentProvider);
        final PaymentTransactionEntity transaction = PaymentTransactionEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .status(transactionStatus)
                .version(0L)
                .pspData(Map.of("orderId", "paypal-order", "status", "CREATED"))
                .build();
        transaction.setPayment(payment);

        final CheckoutSessionEntity session = CheckoutSessionEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .payload(Map.of(
                        "returnUrl", "https://checkout.example/return",
                        "cancelUrl", "https://checkout.example/cancel"))
                .build();
        session.setPayment(payment);
        session.setPaymentTransaction(transaction);
        return session;
    }

    private interface CheckoutCapableProvider extends PaymentProvider, ProviderCheckoutSupport {
    }
}
