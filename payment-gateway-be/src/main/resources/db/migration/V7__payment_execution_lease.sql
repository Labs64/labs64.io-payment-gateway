-- Provider calls run outside database transactions. A bounded lease serializes
-- execution per payment across processes; the token fences stale completions.
ALTER TABLE payment ADD COLUMN execution_token UUID;
ALTER TABLE payment ADD COLUMN in_flight_until TIMESTAMPTZ;
