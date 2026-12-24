package io.labs64.paymentgateway.config;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Stops scheduled workers from starting another item when the application closes. */
@Component
public class WorkerShutdown {
    private volatile boolean stopping;

    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        stopping = true;
    }

    public boolean isStopping() {
        return stopping;
    }
}
