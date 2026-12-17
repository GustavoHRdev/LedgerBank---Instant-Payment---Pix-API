ALTER TABLE processed_messages
    ADD COLUMN expires_at TIMESTAMPTZ;

UPDATE processed_messages
SET expires_at = processed_at + INTERVAL '30 days'
WHERE expires_at IS NULL;

ALTER TABLE processed_messages
    ALTER COLUMN expires_at SET NOT NULL;

CREATE INDEX idx_account_processed_messages_expires_at
    ON processed_messages(expires_at);

COMMENT ON TABLE ledger_entries IS
    'Legacy account-service table. The authoritative financial ledger is payment_db.ledger_entries in payment-service.';
