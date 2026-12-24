CREATE TABLE duplicate_payment_success_outbox (
    id UUID PRIMARY KEY,
    tenant_id TEXT NOT NULL,
    payment_id UUID NOT NULL,
    first_transaction_id UUID NOT NULL,
    duplicate_transaction_id UUID NOT NULL UNIQUE,
    correlation_id TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    lease_token UUID,
    lease_expires_at TIMESTAMPTZ,
    failed_attempt_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK (first_transaction_id <> duplicate_transaction_id)
);

CREATE INDEX ix_duplicate_payment_success_outbox_due ON duplicate_payment_success_outbox (next_attempt_at);
