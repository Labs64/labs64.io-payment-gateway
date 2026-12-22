package io.labs64.paymentgateway.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import io.labs64.paymentgateway.idempotency.IdempotencyInterceptor;
import lombok.RequiredArgsConstructor;

@Configuration
@EnableAspectJAutoProxy(proxyTargetClass = true)
@RequiredArgsConstructor
public class IdempotencyWebConfig implements WebMvcConfigurer {

    private final IdempotencyInterceptor idempotencyInterceptor;

    @Override
    public void addInterceptors(final InterceptorRegistry registry) {
        // Replay must never bypass tenant, scope, or resource authorization.
        registry.addInterceptor(idempotencyInterceptor).order(200);
    }

}
