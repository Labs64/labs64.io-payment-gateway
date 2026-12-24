ALTER TABLE payment_transaction ADD COLUMN provider_call_in_progress BOOLEAN NOT NULL DEFAULT FALSE;

-- Old pending attempts may have sent a provider request before deployment.
UPDATE payment_transaction SET provider_call_in_progress = TRUE WHERE status = 'PENDING';
