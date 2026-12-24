ALTER TABLE payment RENAME COLUMN execution_token TO lease_token;
ALTER TABLE payment RENAME COLUMN in_flight_until TO lease_expires_at;
