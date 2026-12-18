package io.labs64.paymentgateway.psp.providers.paypal;

import java.net.URI;
import java.util.concurrent.TimeUnit;

import com.paypal.sdk.Environment;
import com.paypal.sdk.PaypalServerSdkClient;
import com.paypal.sdk.authentication.ClientCredentialsAuthModel;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Constructs tenant-authenticated PayPal SDK clients without leaking SDK setup into payment logic. */
public final class PaypalClientFactory {

    private static final Logger log = LoggerFactory.getLogger(PaypalClientFactory.class);

    private final URI apiBaseUrl;
    private final PaypalClientProperties properties;
    private final OkHttpClient httpClient;

    public PaypalClientFactory(final PaypalClientProperties properties) {
        this.properties = properties;
        this.apiBaseUrl = properties.apiBaseUrl();

        if (apiBaseUrl != null) {
            if (!apiBaseUrl.isAbsolute() || apiBaseUrl.getHost() == null) {
                throw new IllegalArgumentException("PayPal API base URL must be absolute.");
            }
            log.info("PayPal SDK API base URL overridden: {}", apiBaseUrl);
        }
        final OkHttpClient.Builder httpBuilder = new OkHttpClient.Builder()
                .connectTimeout(properties.connectTimeoutMs(), TimeUnit.MILLISECONDS)
                .readTimeout(properties.readTimeoutMs(), TimeUnit.MILLISECONDS)
                .writeTimeout(properties.readTimeoutMs(), TimeUnit.MILLISECONDS)
                .callTimeout((long) properties.connectTimeoutMs() + properties.readTimeoutMs(), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false);
        if (apiBaseUrl != null) {
            final HttpUrl endpoint = HttpUrl.get(apiBaseUrl);
            httpBuilder.addInterceptor(chain -> {
                        final HttpUrl requestUrl = chain.request().url();
                        final HttpUrl targetUrl = requestUrl.newBuilder()
                                .scheme(endpoint.scheme())
                                .host(endpoint.host())
                                .port(endpoint.port())
                                .build();
                        return chain.proceed(chain.request().newBuilder().url(targetUrl).build());
                    });
        }
        this.httpClient = httpBuilder.build();
    }

    public PaypalServerSdkClient create(
            final String clientId,
            final String clientSecret,
            final Environment environment) {
        final PaypalServerSdkClient.Builder builder = new PaypalServerSdkClient.Builder()
                .environment(environment)
                .clientCredentialsAuth(new ClientCredentialsAuthModel.Builder(clientId, clientSecret).build());
        // Do not let the SDK overwrite the explicit OkHttp timeouts with its defaults.
        builder.httpClientConfig(config -> config.httpClientInstance(httpClient, false));

        return builder.build();
    }

    PaypalClientProperties properties() {
        return properties;
    }

    String apiBaseUri(final PaypalServerSdkClient client) {
        if (apiBaseUrl == null) {
            return client.getBaseUri();
        }
        final String value = apiBaseUrl.toString();
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
