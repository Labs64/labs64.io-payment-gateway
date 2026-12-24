package io.labs64.paymentgateway.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.labs64.paymentgateway.config.PaymentGatewayProperties.PaymentDefinition;
import io.labs64.paymentgateway.correlation.CorrelationEntityType;
import io.labs64.paymentgateway.entity.CheckoutSessionEntity;
import io.labs64.paymentgateway.entity.PaymentEntity;
import io.labs64.paymentgateway.entity.PaymentNextActionEntity;
import io.labs64.paymentgateway.entity.PaymentProviderEntity;
import io.labs64.paymentgateway.entity.PaymentTransactionEntity;
import io.labs64.paymentgateway.exception.NotFoundException;
import io.labs64.paymentgateway.exception.PaymentInProgressException;
import io.labs64.paymentgateway.exception.PaymentOutcomeUnknownException;
import io.labs64.paymentgateway.exception.PreExecutionValidationException;
import io.labs64.paymentgateway.exception.PaymentNotPayableException;
import io.labs64.paymentgateway.mapper.PaymentContextMapper;
import io.labs64.paymentgateway.message.PaymentMessages;
import io.labs64.paymentgateway.message.PaymentTransactionMessages;
import io.labs64.paymentgateway.model.PaymentStatus;
import io.labs64.paymentgateway.model.PaymentTransactionStatus;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.CheckoutPreparationContext;
import io.labs64.paymentgateway.psp.spi.CheckoutSession;
import io.labs64.paymentgateway.psp.spi.CheckoutSessionDraft;
import io.labs64.paymentgateway.psp.spi.PaymentContext;
import io.labs64.paymentgateway.psp.spi.PaymentExecutionRequest;
import io.labs64.paymentgateway.psp.spi.PaymentNextAction;
import io.labs64.paymentgateway.psp.spi.PaymentNextActionType;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.PaymentTransaction;
import io.labs64.paymentgateway.psp.spi.ProviderCheckout;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutSupport;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutUrls;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionFailure;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import io.labs64.paymentgateway.psp.spi.StatusDetails;
import io.labs64.paymentgateway.repository.PaymentNextActionRepository;
import io.labs64.paymentgateway.repository.PaymentProviderRepository;
import io.labs64.paymentgateway.repository.PaymentRepository;
import io.labs64.paymentgateway.repository.PaymentTransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentExecutionServiceTest {

    private static final String TENANT_ID = "tenant-a";
    private static final String PROVIDER = "stripe";

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentProviderRepository paymentProviderRepository;

    private static final Map<UUID, PaymentProviderEntity> TEST_PROVIDERS = new ConcurrentHashMap<>();

    @Mock
    private PaymentTransactionRepository paymentTransactionRepository;

    @Mock
    private PaymentNextActionRepository nextActionRepository;

    private final AtomicBoolean insideTransaction = new AtomicBoolean();

    @Mock
    private CorrelationTraceService correlationTraceService;

    @Mock
    private PaymentProviderService paymentProviderService;

    @Mock
    private PaymentTransactionService transactionService;

    @Mock
    private PaymentNextActionService paymentNextActionService;

    @Mock
    private CheckoutSessionService checkoutSessionService;

    @Mock
    private CheckoutCallbackUrlFactory checkoutCallbackUrlFactory;

    @Mock
    private PaymentContextMapper paymentContextMapper;

    @Mock
    private PaymentDefinitionService paymentDefinitionService;

    @Mock
    private PaymentProviderRegistry providerRegistry;

    @Mock
    private PaymentEventPublisher paymentEventPublisher;

    @Mock
    private PaymentMessages msg;

    @Mock
    private PaymentTransactionMessages transactionMessages;

    @Mock
    private PaymentProvider pspProvider;

    @Mock
    private CheckoutCapableProvider checkoutCapableProvider;

    private PaymentServiceImpl service;
    private PaymentExecutionService executionService;

    @BeforeEach
    void setUpExecutionService() {
        final PaymentExecutionService target = new PaymentExecutionService(
                paymentRepository, paymentProviderRepository, paymentTransactionRepository, nextActionRepository, correlationTraceService,
                transactionService, paymentNextActionService, checkoutSessionService, checkoutCallbackUrlFactory,
                paymentContextMapper, paymentDefinitionService, providerRegistry, msg, transactionMessages);

        // Exercise the real Spring annotation interceptor without opening database connections.
        final PlatformTransactionManager transactionManager = Mockito.mock(PlatformTransactionManager.class);
        Mockito.lenient().when(transactionManager.getTransaction(any())).thenAnswer(invocation -> {
            assertThat(insideTransaction.getAndSet(true)).isFalse();
            return new SimpleTransactionStatus();
        });
        Mockito.lenient().doAnswer(invocation -> {
            insideTransaction.set(false);
            return null;
        }).when(transactionManager).commit(any());
        Mockito.lenient().doAnswer(invocation -> {
            insideTransaction.set(false);
            return null;
        }).when(transactionManager).rollback(any());

        final TransactionInterceptor interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactionManager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());

        final ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(interceptor);
        executionService = (PaymentExecutionService) factory.getProxy();

        service = new PaymentServiceImpl(paymentRepository, correlationTraceService, paymentProviderService,
                paymentDefinitionService, executionService, paymentEventPublisher, msg);

        Mockito.lenient().when(transactionService.applyExecutionResult(any(), any(), any()))
                .thenAnswer(invocation -> new PaymentTransitionOutcome(invocation.getArgument(0), true));

        Mockito.lenient().when(paymentRepository.executionTime()).thenAnswer(invocation -> {
            assertThat(insideTransaction.get()).isTrue();
            return Instant.parse("2026-12-10T12:00:00Z");
        });
        Mockito.lenient().when(paymentProviderRepository.findByTenantIdAndIdForUpdate(any(), any()))
                .thenAnswer(invocation -> Optional.ofNullable(TEST_PROVIDERS.get(invocation.getArgument(1))));
    }

    @Test
    void payExecutesProviderAndClosesOneTimePaymentOnSuccess() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity transaction = transaction(payment);
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentResult result = new PaymentResult(
                PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS,
                Map.of("pspReference", "ok"),
                new StatusDetails("SUCCESS", "Success"),
                null);

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(transactionService.create(any(), any())).thenReturn(transaction);
        when(paymentTransactionRepository.findByIdAndTenantId(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(paymentContextMapper.toContext(
                payment,
                transaction,
                payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(),
                null)).thenReturn(context);
        when(pspProvider.execute(any(PaymentContext.class))).thenAnswer(invocation -> {
            assertThat(insideTransaction.get()).isFalse();
            return result;
        });

        Mockito.doAnswer(invocation -> {
            assertThat(insideTransaction.get()).isTrue();
            return new PaymentTransitionOutcome(transaction, true);
        }).when(transactionService).applyExecutionResult(transaction, result, transaction.getVersion());

        final PayPaymentResponse response = service.pay(TENANT_ID, payment.getId());

        assertThat(insideTransaction.get()).isFalse();
        assertThat(response.payment()).isSameAs(payment);
        assertThat(response.transaction()).isSameAs(transaction);
        verify(correlationTraceService).attach(CorrelationEntityType.PAYMENT_TRANSACTION, transaction.getId());
        verify(transactionService).applyExecutionResult(transaction, result, transaction.getVersion());
    }

    @Test
    void separateRecurringExecutionsCreateSeparateAttempts() {
        final PaymentEntity payment = payment();
        payment.setRecurrence(Map.of("type", "DURATION", "expression", "P1M", "timezone", "UTC"));
        final PaymentTransactionEntity first = transaction(payment);
        final PaymentTransactionEntity second = transaction(payment);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(transactionService.create(any(), any())).thenReturn(first, second);
        when(paymentContextMapper.toContext(any(), any(), any(), any(), any()))
                .thenReturn(new PaymentContext(null, null, null));

        final PaymentExecutionService.PreparedAttempt firstAttempt = executionService.prepare(
                TENANT_ID, payment.getId(), PaymentExecutionRequest.empty());
        executionService.releaseExecution(firstAttempt);
        final PaymentExecutionService.PreparedAttempt secondAttempt = executionService.prepare(
                TENANT_ID, payment.getId(), PaymentExecutionRequest.empty());

        assertThat(firstAttempt.transactionId()).isNotEqualTo(secondAttempt.transactionId());
        verify(paymentTransactionRepository, never())
                .findFirstByTenantIdAndPaymentIdAndStatusOrderByCreatedAtDesc(any(), any(), any());
    }

    @Test
    void payCreatesCheckoutSessionForCheckoutProviderAndStoresNextActionOnSession() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity transaction = transaction(payment);
        final PaymentExecutionRequest executionRequest = new PaymentExecutionRequest(Map.of(
                "returnUrl", "https://checkout.example/return"));
        final CheckoutPreparationContext preparationContext = new CheckoutPreparationContext(
                null,
                null,
                executionRequest);
        final CheckoutSessionDraft draft = new CheckoutSessionDraft(executionRequest.checkout(), null);
        final CheckoutSessionEntity session = CheckoutSessionEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .paymentId(payment.getId())
                .paymentTransactionId(transaction.getId())
                .payload(draft.payload())
                .build();
        final ProviderCheckoutUrls checkoutUrls = new ProviderCheckoutUrls(
                "https://gateway.example/providers/stripe/checkout-sessions/session/return",
                "https://gateway.example/providers/stripe/checkout-sessions/session/cancel");
        final CheckoutSession providerSession =
                new CheckoutSession(
                        session.getId(), session.getPayload(), null, null);
        final ProviderCheckout checkout = new ProviderCheckout(providerSession, checkoutUrls);
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentNextAction nextAction = new PaymentNextAction(
                PaymentNextActionType.REDIRECT,
                Map.of("redirectUrl", "https://paypal.example/approve"));

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(transactionService.create(any(), any())).thenReturn(transaction);
        when(paymentTransactionRepository.findByIdAndTenantId(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(checkoutCapableProvider);
        when(paymentContextMapper.toCheckoutPreparationContext(payment, payment.getPaymentProvider(), executionRequest))
                .thenReturn(preparationContext);
        when(checkoutCapableProvider.prepareCheckoutSession(preparationContext)).thenReturn(Optional.of(draft));
        when(checkoutSessionService.create(transaction, draft.payload(), draft.expiresAt())).thenReturn(session);
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, transaction.getId())).thenReturn(Optional.of(session));
        when(paymentContextMapper.toCheckoutSession(session)).thenReturn(providerSession);
        when(checkoutCallbackUrlFactory.create(PROVIDER, session.getId())).thenReturn(checkoutUrls);
        when(paymentContextMapper.toContext(
                payment, transaction, payment.getPaymentProvider(), executionRequest, checkout))
                .thenReturn(context);
        final PaymentResult result = new PaymentResult(
                PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                Map.of("orderId", "paypal-order"),
                null,
                nextAction);
        when(checkoutCapableProvider.execute(context)).thenReturn(result);

        final PayPaymentResponse response = service.pay(TENANT_ID, payment.getId(), executionRequest);

        assertThat(response.nextAction()).isSameAs(nextAction);
        verify(transactionService).applyExecutionResult(transaction, result, transaction.getVersion());
        verify(checkoutSessionService).create(transaction, draft.payload(), draft.expiresAt());
        verify(checkoutSessionService).updateNextAction(
                eq(TENANT_ID),
                eq(session.getId()),
                eq(Map.of("type", "REDIRECT", "details", Map.of("redirectUrl", "https://paypal.example/approve"))));
        verify(paymentNextActionService, never()).create(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repeatedHostedPayPassesOptionalSavedNextActionToAdapter(final boolean hasNextAction) {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity existing = transaction(payment);
        final PaymentExecutionRequest request = new PaymentExecutionRequest(Map.of(
                "returnUrl", "https://checkout.example/return"));
        final CheckoutPreparationContext preparationContext = new CheckoutPreparationContext(null, null, request);
        final CheckoutSessionDraft draft = new CheckoutSessionDraft(request.checkout(), null);
        final Map<String, Object> details = Map.of("url", "https://provider.example/continue");
        final PaymentNextAction savedAction = hasNextAction
                ? new PaymentNextAction(PaymentNextActionType.REDIRECT, details) : null;
        final Map<String, Object> savedData = hasNextAction
                ? Map.of("type", "REDIRECT", "details", details) : null;
        final CheckoutSessionEntity session = CheckoutSessionEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .paymentId(payment.getId())
                .paymentTransactionId(existing.getId())
                .payload(draft.payload())
                .nextAction(savedData)
                .build();
        final ProviderCheckoutUrls urls = new ProviderCheckoutUrls(
                "https://gateway.example/return", "https://gateway.example/cancel");
        final ProviderCheckout checkout = new ProviderCheckout(
                new CheckoutSession(
                        session.getId(), session.getPayload(), savedData, null), urls);
        final PaymentContext context = new PaymentContext(null, null, null, request, checkout);

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID))
                .thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(checkoutCapableProvider);
        when(paymentContextMapper.toCheckoutPreparationContext(payment, payment.getPaymentProvider(), request))
                .thenReturn(preparationContext);
        when(checkoutCapableProvider.prepareCheckoutSession(preparationContext)).thenReturn(Optional.of(draft));
        when(paymentTransactionRepository.findFirstByTenantIdAndPaymentIdAndStatusOrderByCreatedAtDesc(
                TENANT_ID, payment.getId(), PaymentTransactionStatus.PENDING)).thenReturn(Optional.of(existing));
        when(paymentTransactionRepository.findByIdAndTenantId(existing.getId(), TENANT_ID))
                .thenReturn(Optional.of(existing));
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, existing.getId()))
                .thenReturn(Optional.of(session));
        when(paymentContextMapper.toCheckoutSession(session)).thenReturn(checkout.session());
        when(checkoutCallbackUrlFactory.create(PROVIDER, session.getId())).thenReturn(urls);
        when(paymentContextMapper.toContext(payment, existing, payment.getPaymentProvider(), request, checkout))
                .thenReturn(context);
        when(checkoutCapableProvider.execute(any())).thenAnswer(invocation -> {
            final PaymentContext actual = invocation.getArgument(0);
            assertThat(insideTransaction.get()).isFalse();
            assertThat(actual.nextAction()).isEqualTo(savedAction);
            assertThat(actual.checkout()).isSameAs(checkout);
            assertThat(actual.request()).isSameAs(request);

            return new PaymentResult(PROVIDER,
                    io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                    Map.of(), null, null);
        });

        service.pay(TENANT_ID, payment.getId(), request);

        verify(checkoutCapableProvider).execute(any());
        verify(transactionService, never()).create(any(), any());
        verify(checkoutSessionService, never()).create(any(), any(), any());
        verify(nextActionRepository, never()).findByTransaction_Id(any());
    }

    @Test
    void payRejectsDisabledProviderBeforeCreatingTransaction() {
        final PaymentEntity payment = payment();

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.empty());
        when(msg.providerDisabled(PROVIDER)).thenReturn("disabled");

        assertThatThrownBy(() -> service.pay(TENANT_ID, payment.getId()))
                .isInstanceOf(PaymentNotPayableException.class)
                .hasMessage("disabled");

        verify(transactionService, never()).create(any(), any());
        verify(providerRegistry, never()).getProvider(any());
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void payRejectsInactiveProviderBeforeCreatingTransaction() {
        final PaymentEntity payment = payment();
        payment.setPaymentProvider(paymentProvider(false));

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(msg.inactivePaymentProvider(PROVIDER)).thenReturn("inactive");

        assertThatThrownBy(() -> service.pay(TENANT_ID, payment.getId()))
                .isInstanceOf(PaymentNotPayableException.class)
                .hasMessage("inactive");

        verify(transactionService, never()).create(any(), any());
        verify(paymentDefinitionService, never()).findEnabled(any());
        verify(providerRegistry, never()).getProvider(any());
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
    }

    @Test
    void payRejectsInvalidCheckoutRequestBeforeCreatingTransaction() {
        final PaymentEntity payment = payment();
        final PaymentExecutionRequest executionRequest = new PaymentExecutionRequest(Map.of(
                "cancelUrl", "https://checkout.example/cancel"));
        final CheckoutPreparationContext preparationContext = new CheckoutPreparationContext(
                null,
                null,
                executionRequest);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(checkoutCapableProvider);
        when(paymentContextMapper.toCheckoutPreparationContext(
                payment, payment.getPaymentProvider(), executionRequest)).thenReturn(preparationContext);
        when(checkoutCapableProvider.prepareCheckoutSession(preparationContext))
                .thenThrow(new ProviderValidationException("Stripe checkout requires returnUrl."));

        assertThatThrownBy(() -> service.pay(TENANT_ID, payment.getId(), executionRequest))
                .isInstanceOf(PreExecutionValidationException.class)
                .hasMessage("Stripe checkout requires returnUrl.");

        verify(transactionService, never()).create(any(), any());
        verify(correlationTraceService, never()).attach(any(), any());
        verify(checkoutSessionService, never()).create(any(), any(), any());
        verify(checkoutCapableProvider, never()).execute(any());
    }

    @Test
    void payLeavesTransactionPendingWhenProviderExecutionHasNoDefinitiveResult() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity transaction = transaction(payment);
        final PaymentContext context = new PaymentContext(null, null, null);

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(transactionService.create(any(), any())).thenReturn(transaction);
        when(paymentTransactionRepository.findByIdAndTenantId(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(paymentContextMapper.toContext(
                payment,
                transaction,
                payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(),
                null)).thenReturn(context);
        when(pspProvider.execute(context)).thenThrow(new ProviderExecutionException(
                ProviderExecutionFailure.UNAVAILABLE,
                "PayPal order creation failed."));
        when(transactionService.recordExecutionFailure(
                transaction,
                ProviderExecutionFailure.UNAVAILABLE, transaction.getVersion())).thenAnswer(invocation -> {
            assertThat(insideTransaction.get()).isTrue();
            return new PaymentTransitionOutcome(transaction, true);
        });

        final PayPaymentResponse response = service.pay(TENANT_ID, payment.getId());

        assertThat(insideTransaction.get()).isFalse();
        assertThat(response.transaction().getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
        assertThat(response.nextAction()).isNull();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.READY);
        verify(transactionService).recordExecutionFailure(
                transaction, ProviderExecutionFailure.UNAVAILABLE, transaction.getVersion());
        verify(paymentEventPublisher, never()).publishFinalized(any(), any());
        verify(paymentEventPublisher, never()).publishClosed(any(), any());
        verify(paymentNextActionService, never()).create(any(), any());
    }

    @Test
    void payRejectsNotReadyPaymentBeforeCreatingTransaction() {
        final PaymentEntity payment = payment();
        payment.setStatus(PaymentStatus.CLOSED);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(msg.notPayable(payment.getId())).thenReturn("not payable");

        assertThatThrownBy(() -> service.pay(TENANT_ID, payment.getId()))
                .isInstanceOf(PaymentNotPayableException.class);

        verify(transactionService, never()).create(any(), any());
    }

    @Test
    void createPendingTransactionUsesTenantAndPayment() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity transaction = transaction(payment);
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentResult result = new PaymentResult(
                PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                Map.of(),
                null,
                null);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(transactionService.create(any(), any())).thenReturn(transaction);
        when(paymentTransactionRepository.findByIdAndTenantId(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(paymentContextMapper.toContext(
                payment,
                transaction,
                payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(),
                null)).thenReturn(context);
        when(pspProvider.execute(context)).thenAnswer(invocation -> {
            assertThat(insideTransaction.get()).isFalse();
            assertThat(transaction.isProviderCallInProgress()).isTrue();
            return result;
        });

        service.pay(TENANT_ID, payment.getId());

        final ArgumentCaptor<PaymentTransactionEntity> captor = ArgumentCaptor.forClass(PaymentTransactionEntity.class);
        verify(transactionService).create(eq(TENANT_ID), captor.capture());
        assertThat(captor.getValue().getTenantId()).isEqualTo(TENANT_ID);
        assertThat(captor.getValue().getPayment()).isSameAs(payment);
        assertThat(captor.getValue().getStatus()).isEqualTo(PaymentTransactionStatus.PENDING);
    }

    @Test
    void repeatedPayExecutesAdapterWithExistingAttempt() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity existing = transaction(payment);
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentNextAction action = new PaymentNextAction(PaymentNextActionType.REDIRECT,
                Map.of("url", "https://provider.example/continue"));
        final PaymentResult result = new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                Map.of("opaque", "provider-owned"), null, action);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(paymentTransactionRepository.findFirstByTenantIdAndPaymentIdAndStatusOrderByCreatedAtDesc(
                TENANT_ID, payment.getId(), PaymentTransactionStatus.PENDING)).thenReturn(Optional.of(existing));
        when(paymentTransactionRepository.findByIdAndTenantId(existing.getId(), TENANT_ID)).thenReturn(Optional.of(existing));
        when(paymentContextMapper.toContext(payment, existing, payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(), null)).thenReturn(context);
        when(pspProvider.execute(any(PaymentContext.class))).thenAnswer(invocation -> {
            assertThat(insideTransaction.get()).isFalse();
            return result;
        });

        final PayPaymentResponse response = service.pay(TENANT_ID, payment.getId());

        assertThat(response.transaction()).isSameAs(existing);
        assertThat(response.nextAction()).isSameAs(action);
        final ArgumentCaptor<PaymentContext> continued = ArgumentCaptor.forClass(PaymentContext.class);
        verify(pspProvider).execute(continued.capture());
        assertThat(continued.getValue().continuation()).isTrue();
        verify(transactionService, never()).create(any(), any());
    }

    @Test
    void rejectsPayWhileProviderExecutionLeaseIsActive() {
        final PaymentEntity payment = payment();
        payment.setLeaseToken(UUID.randomUUID());
        payment.setLeaseExpiresAt(OffsetDateTime.parse("2026-12-10T12:05:00Z"));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID))
                .thenReturn(Optional.of(payment));

        assertThatThrownBy(() -> service.pay(TENANT_ID, payment.getId()))
                .isInstanceOf(PaymentInProgressException.class);

        verify(providerRegistry, never()).getProvider(any());
        verify(transactionService, never()).create(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void staleCompletionCannotOverwriteAnotherExecution(final boolean technicalFailure) {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity existing = transaction(payment);
        final PaymentContext context = new PaymentContext(null, null, null);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(paymentTransactionRepository.findFirstByTenantIdAndPaymentIdAndStatusOrderByCreatedAtDesc(
                TENANT_ID, payment.getId(), PaymentTransactionStatus.PENDING)).thenReturn(Optional.of(existing));
        when(paymentContextMapper.toContext(payment, existing, payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(), null)).thenReturn(context);
        when(pspProvider.execute(any(PaymentContext.class))).thenAnswer(invocation -> {
            // Another execution has taken over after the original lease expired.
            payment.setLeaseToken(UUID.randomUUID());
            if (technicalFailure) {
                throw new ProviderExecutionException(ProviderExecutionFailure.UNAVAILABLE,
                        "Provider request failed");
            }
            return new PaymentResult(PROVIDER, io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING,
                    Map.of(), null, null);
        });

        assertThatThrownBy(() -> service.pay(TENANT_ID, payment.getId()))
                .isInstanceOf(PaymentOutcomeUnknownException.class);
        verify(transactionService, never()).applyExecutionResult(any(), any(), any());
        verify(transactionService, never()).recordExecutionFailure(any(), any(), any());
    }

    @Test
    void confirmedSuccessIsAppliedEvenAfterExecutionLeaseChangesOwner() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity transaction = transaction(payment);
        final PaymentContext context = new PaymentContext(null, null, null);
        final PaymentResult success = new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.SUCCESS, Map.of(), null, null);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(transactionService.create(any(), any())).thenReturn(transaction);
        when(paymentTransactionRepository.findByIdAndTenantId(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(paymentContextMapper.toContext(payment, transaction, payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(), null)).thenReturn(context);
        when(pspProvider.execute(any())).thenAnswer(invocation -> {
            payment.setLeaseToken(UUID.randomUUID());
            return success;
        });
        when(transactionService.applyResult(transaction, success)).thenReturn(transaction);
        assertThat(service.pay(TENANT_ID, payment.getId()).transaction()).isSameAs(transaction);
        verify(transactionService).applyResult(transaction, success);
    }

    @Test
    void preparationCapturesVersionAfterFlushingNewAttempt() {
        final PaymentEntity payment = payment();
        final PaymentTransactionEntity transaction = transaction(payment);
        transaction.setVersion(null);
        final PaymentContext context = new PaymentContext(null, null, null);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentDefinitionService.findEnabled(PROVIDER)).thenReturn(Optional.of(definition()));
        when(providerRegistry.getProvider(PROVIDER)).thenReturn(pspProvider);
        when(transactionService.create(any(), any())).thenReturn(transaction);
        when(paymentContextMapper.toContext(payment, transaction, payment.getPaymentProvider(),
                PaymentExecutionRequest.empty(), null)).thenReturn(context);
        Mockito.doAnswer(invocation -> {
            transaction.setVersion(0L);
            return null;
        }).when(paymentTransactionRepository).flush();

        final PaymentExecutionService.PreparedAttempt attempt = executionService.prepare(
                TENANT_ID, payment.getId(), PaymentExecutionRequest.empty());

        assertThat(attempt.transactionVersion()).isEqualTo(0L);
        assertThat(attempt.transactionId()).isEqualTo(transaction.getId());
        verify(pspProvider, never()).execute(any());
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void completionUsesReturnedEntityAndChangesActionOnlyForAcceptedResult(
            final boolean hosted, final boolean applied) {
        final PaymentEntity payment = payment();
        final UUID token = UUID.randomUUID();
        payment.setLeaseToken(token);
        final PaymentTransactionEntity original = transaction(payment);
        original.setVersion(1L);
        final PaymentTransactionEntity current = transaction(payment);
        current.setId(original.getId());
        current.setVersion(2L);
        final PaymentNextAction action = new PaymentNextAction(PaymentNextActionType.REDIRECT,
                Map.of("url", "https://provider.example/current"));
        final CheckoutSessionEntity session = hosted ? CheckoutSessionEntity.builder()
                .id(UUID.randomUUID()).tenantId(TENANT_ID).paymentTransactionId(original.getId())
                .nextAction(Map.of("type", "REDIRECT", "details", action.details())).build() : null;
        final PaymentResult result = new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING, Map.of(), null, null);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, payment.getId(), original.getId(), 1L, token, pspProvider, new PaymentContext(null, null, null));

        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentTransactionRepository.findByIdAndTenantId(original.getId(), TENANT_ID)).thenReturn(Optional.of(original));
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, original.getId()))
                .thenReturn(Optional.ofNullable(session));
        when(transactionService.applyExecutionResult(original, result, 1L))
                .thenReturn(new PaymentTransitionOutcome(current, applied));

        if (!hosted && !applied) {
            when(nextActionRepository.findByTransaction_Id(original.getId())).thenReturn(Optional.of(
                    PaymentNextActionEntity.builder()
                            .transaction(current).type("REDIRECT").details(action.details()).build()));
        }

        final PayPaymentResponse response = executionService.complete(attempt, result);

        assertThat(response.transaction()).isSameAs(current);
        assertThat(response.nextAction()).isEqualTo(applied ? null : action);
        assertThat(payment.getLeaseToken()).isNull();
        assertThat(payment.getLeaseExpiresAt()).isNull();

        if (applied && hosted) {
            verify(checkoutSessionService).updateNextAction(TENANT_ID, session.getId(), null);
        } else {
            verify(checkoutSessionService, never()).updateNextAction(any(), any(), any());
        }

        if (applied && !hosted) {
            verify(paymentNextActionService).deleteByTransactionId(current.getId());
        } else {
            verify(paymentNextActionService, never()).deleteByTransactionId(any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completionKeepsPriorUncertaintyUntilProviderResolvesIt(final boolean resolved) {
        final PaymentEntity payment = payment();
        final UUID token = UUID.randomUUID();
        payment.setLeaseToken(token);
        final PaymentTransactionEntity transaction = transaction(payment);
        transaction.setProviderCallInProgress(true);
        final PaymentTransaction snapshot = new PaymentTransaction(transaction.getId(),
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING, Map.of(), true);
        final PaymentContext context = new PaymentContext(null, snapshot, null);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(TENANT_ID, payment.getId(),
                transaction.getId(), 1L, token, pspProvider, context);
        final PaymentResult result = new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING, Map.of(), null, null, resolved);
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentTransactionRepository.findByIdAndTenantId(transaction.getId(), TENANT_ID)).thenReturn(Optional.of(transaction));
        when(transactionService.applyExecutionResult(transaction, result, 1L))
                .thenReturn(new PaymentTransitionOutcome(transaction, true));
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, transaction.getId())).thenReturn(Optional.empty());

        executionService.complete(attempt, result);
        assertThat(transaction.isProviderCallInProgress()).isEqualTo(!resolved);
        assertThat(payment.getLeaseToken()).isNull();
    }

    @Test
    void ignoredTechnicalFailureReturnsCurrentSavedActionWithoutChangingIt() {
        final PaymentEntity payment = payment();
        final UUID token = UUID.randomUUID();
        payment.setLeaseToken(token);
        final PaymentTransactionEntity current = transaction(payment);
        current.setVersion(2L);
        final PaymentNextAction action = new PaymentNextAction(PaymentNextActionType.REDIRECT,
                Map.of("url", "https://provider.example/current"));
        final CheckoutSessionEntity session = CheckoutSessionEntity.builder()
                .id(UUID.randomUUID()).tenantId(TENANT_ID).paymentTransactionId(current.getId())
                .nextAction(Map.of("type", "REDIRECT", "details", action.details())).build();
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, payment.getId(), current.getId(), 1L, token, pspProvider, new PaymentContext(null, null, null));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(paymentTransactionRepository.findByIdAndTenantId(current.getId(), TENANT_ID)).thenReturn(Optional.of(current));
        when(transactionService.recordExecutionFailure(current,
                ProviderExecutionFailure.UNAVAILABLE, 1L))
                .thenReturn(new PaymentTransitionOutcome(current, false));
        when(checkoutSessionService.findByPaymentTransactionId(TENANT_ID, current.getId())).thenReturn(Optional.of(session));

        final PayPaymentResponse response = executionService.recordFailure(
                attempt, ProviderExecutionFailure.UNAVAILABLE);

        assertThat(response.transaction()).isSameAs(current);
        assertThat(response.nextAction()).isEqualTo(action);
        verify(checkoutSessionService, never()).updateNextAction(any(), any(), any());
    }

    @Test
    void missingTransactionUsesTransactionMessage() {
        final PaymentEntity payment = payment();
        final UUID transactionId = UUID.randomUUID();
        final UUID token = UUID.randomUUID();
        payment.setLeaseToken(token);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, payment.getId(), transactionId, 0L, token, pspProvider, new PaymentContext(null, null, null));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));
        when(transactionMessages.notFound(transactionId)).thenReturn("Transaction missing");

        assertThatThrownBy(() -> executionService.complete(attempt, new PaymentResult(PROVIDER,
                io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING, Map.of(), null, null)))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("Transaction missing");

        verify(msg, never()).notFound(transactionId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releaseExecutionOnlyClearsLeaseOwnedByThisAttempt(final boolean ownsLease) {
        final PaymentEntity payment = payment();
        final UUID token = UUID.randomUUID();
        final UUID currentToken = ownsLease ? token : UUID.randomUUID();
        final OffsetDateTime expiry = OffsetDateTime.parse("2026-12-10T12:05:00Z");
        payment.setLeaseToken(currentToken);
        payment.setLeaseExpiresAt(expiry);
        final PaymentExecutionService.PreparedAttempt attempt = new PaymentExecutionService.PreparedAttempt(
                TENANT_ID, payment.getId(), UUID.randomUUID(), 0L, token, pspProvider, new PaymentContext(null, null, null));
        when(paymentRepository.findByIdAndTenantIdForUpdate(payment.getId(), TENANT_ID)).thenReturn(Optional.of(payment));

        executionService.releaseExecution(attempt);

        assertThat(payment.getLeaseToken()).isEqualTo(ownsLease ? null : currentToken);
        assertThat(payment.getLeaseExpiresAt()).isEqualTo(ownsLease ? null : expiry);
        verify(transactionService, never()).applyExecutionResult(any(), any(), any());
    }

    private static PaymentEntity payment() {
        final PaymentProviderEntity provider = paymentProvider(true);
        return PaymentEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .paymentProvider(provider)
                .paymentProviderId(provider.getId())
                .status(PaymentStatus.READY)
                .purchaseOrder(Map.of("grossAmount", 3000L, "currency", "USD"))
                .build();
    }

    private static PaymentProviderEntity paymentProvider(final boolean active) {
        final PaymentProviderEntity provider = PaymentProviderEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .provider(PROVIDER)
                .active(active)
                .build();
        TEST_PROVIDERS.put(provider.getId(), provider);
        return provider;
    }

    private static PaymentTransactionEntity transaction(final PaymentEntity payment) {
        return PaymentTransactionEntity.builder()
                .id(UUID.randomUUID())
                .tenantId(TENANT_ID)
                .payment(payment)
                .status(PaymentTransactionStatus.PENDING)
                .version(0L)
                .build();
    }

    private static PaymentDefinition definition() {
        final PaymentDefinition definition = new PaymentDefinition();
        definition.setProvider(PROVIDER);
        definition.setEnabled(true);
        return definition;
    }

    private interface CheckoutCapableProvider extends PaymentProvider, ProviderCheckoutSupport {
    }
}
