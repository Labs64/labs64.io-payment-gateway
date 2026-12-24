-- Versions distinguish the pre-provider snapshot from newer callback/webhook updates.
ALTER TABLE payment_transaction ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
