CREATE TABLE webhook_event (
    id UUID PRIMARY KEY,
    payment_transaction_id UUID NOT NULL REFERENCES payment_transaction(id),
    payment_provider_id UUID NOT NULL REFERENCES payment_provider(id),
    provider_event_id TEXT NOT NULL,
    request TEXT NOT NULL,
    lease_token UUID,
    lease_expires_at TIMESTAMPTZ,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (payment_provider_id, provider_event_id)
);
CREATE INDEX ix_webhook_event_due ON webhook_event (next_attempt_at);
