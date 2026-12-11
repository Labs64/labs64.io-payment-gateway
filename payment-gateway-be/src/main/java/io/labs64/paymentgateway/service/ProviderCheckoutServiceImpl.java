package io.labs64.paymentgateway.service;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.labs64.paymentgateway.config.PaymentGatewayProperties;
import io.labs64.paymentgateway.exception.ValidationException;
import io.labs64.paymentgateway.psp.internal.PaymentProviderRegistry;
import io.labs64.paymentgateway.psp.spi.PaymentNextAction;
import io.labs64.paymentgateway.psp.spi.PaymentProvider;
import io.labs64.paymentgateway.psp.spi.PaymentResult;
import io.labs64.paymentgateway.psp.spi.ProviderCheckoutSupport;
import io.labs64.paymentgateway.psp.spi.ProviderExecutionException;
import io.labs64.paymentgateway.psp.spi.ProviderValidationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;

/** Default {@link ProviderCheckoutService} implementation. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProviderCheckoutServiceImpl implements ProviderCheckoutService {

    private final ProviderCallbackPersistenceService persistenceService;
    private final PaymentProviderRegistry providerRegistry;
    private final PaymentGatewayProperties properties;

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public URI complete(final String provider, final UUID sessionId, final Map<String, List<String>> queryParams) {
        final ProviderCallbackPersistenceService.PreparedCheckout prepared =
                persistenceService.prepareCheckout(provider, sessionId, queryParams);

        final PaymentResult result;
        try {
            result = checkoutSupport(provider).completeCheckout(prepared.context());
        } catch (ProviderValidationException ex) {
            log.warn("Payment provider checkout completion rejected: sessionId={}, paymentTransactionId={}, provider={}, message={}",
                    sessionId, prepared.transaction().transactionId(), provider, ex.getMessage());

            return fallbackRedirect();
        } catch (ProviderExecutionException ex) {
            log.warn("Payment provider checkout completion failed: sessionId={}, paymentTransactionId={}, provider={}, message={}",
                    sessionId, prepared.transaction().transactionId(), provider, ex.getMessage(), ex);
            persistenceService.recordFailure(prepared.transaction(), ex.failure());

            return fallbackRedirect();
        }

        persistenceService.applyResult(prepared.transaction(), result);

        return withCheckoutIdentifiers(redirectFrom(result.nextAction()), prepared.sessionId());
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public URI cancel(final String provider, final UUID sessionId, final Map<String, List<String>> queryParams) {
        final ProviderCallbackPersistenceService.PreparedCheckout prepared =
                persistenceService.prepareCheckout(provider, sessionId, queryParams);

        final PaymentResult result;
        try {
            result = checkoutSupport(provider).cancelCheckout(prepared.context());
        } catch (ProviderValidationException ex) {
            log.warn("Payment provider checkout cancellation rejected: sessionId={}, paymentTransactionId={}, provider={}, message={}",
                    sessionId, prepared.transaction().transactionId(), provider, ex.getMessage());

            return fallbackRedirect();
        } catch (ProviderExecutionException ex) {
            log.warn("Payment provider checkout cancellation failed: sessionId={}, paymentTransactionId={}, provider={}, message={}",
                    sessionId, prepared.transaction().transactionId(), provider, ex.getMessage(), ex);
            persistenceService.recordFailure(prepared.transaction(), ex.failure());

            return fallbackRedirect();
        }

        // A browser cancellation is navigation, not proof of a PSP state change.
        if (!io.labs64.paymentgateway.psp.spi.PaymentTransactionStatus.PENDING.equals(result.status())) {
            persistenceService.applyResult(prepared.transaction(), result);
        }

        return withCheckoutIdentifiers(redirectFrom(result.nextAction()), prepared.sessionId());
    }

    private ProviderCheckoutSupport checkoutSupport(final String provider) {
        final PaymentProvider paymentProvider = providerRegistry.getProvider(provider);
        if (!(paymentProvider instanceof ProviderCheckoutSupport checkoutSupport)) {
            throw new ValidationException("Payment provider does not support checkout callbacks: " + provider);
        }

        return checkoutSupport;
    }

    private URI redirectFrom(final PaymentNextAction nextAction) {
        if (nextAction != null && nextAction.details() != null) {
            final Object url = nextAction.details().getOrDefault("url", nextAction.details().get("redirectUrl"));
            if (url instanceof String stringUrl && !stringUrl.isBlank()) {
                return URI.create(stringUrl);
            }
        }
        return fallbackRedirect();
    }

    private URI fallbackRedirect() {
        return properties.getCheckoutFallbackRedirectUrl();
    }

    private URI withCheckoutIdentifiers(final URI location, final UUID sessionId) {
        return UriComponentsBuilder.fromUri(location)
                .queryParam("sessionId", sessionId)
                .build(true)
                .toUri();
    }

}
