package io.labs64.paymentgateway.service;

import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/** Exercises Spring transaction propagation without database connections. */
final class TransactionBoundaryProbe {

    private boolean active;
    private int commits;
    private final ProbeTransactionManager manager = new ProbeTransactionManager();

    boolean active() {
        return active;
    }

    int commits() {
        return commits;
    }

    @SuppressWarnings("unchecked")
    <T> T proxy(final T target) {
        final TransactionInterceptor interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());

        final ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(interceptor);

        return (T) factory.getProxy();
    }

    private static final class ProbeTransaction {
        private boolean active;

        private ProbeTransaction(final boolean active) {
            this.active = active;
        }
    }

    private final class ProbeTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new ProbeTransaction(active);
        }

        @Override
        protected boolean isExistingTransaction(final Object transaction) {
            return ((ProbeTransaction) transaction).active;
        }

        @Override
        protected void doBegin(final Object transaction, final TransactionDefinition definition) {
            ((ProbeTransaction) transaction).active = true;
            active = true;
        }

        @Override
        protected void doCommit(final DefaultTransactionStatus status) {
            commits++;
        }

        @Override
        protected void doRollback(final DefaultTransactionStatus status) { }

        @Override
        protected Object doSuspend(final Object transaction) {
            ((ProbeTransaction) transaction).active = false;
            active = false;

            return Boolean.TRUE;
        }

        @Override
        protected void doResume(final Object transaction, final Object suspendedResources) {
            if (transaction != null) {
                ((ProbeTransaction) transaction).active = true;
            }
            active = true;
        }

        @Override
        protected void doCleanupAfterCompletion(final Object transaction) {
            ((ProbeTransaction) transaction).active = false;
            active = false;
        }
    }
}
