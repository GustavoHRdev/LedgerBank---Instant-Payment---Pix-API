-- Deterministic ledger ordering: created_at can tie inside one transaction,
-- so running_balance reads must follow a monotonic sequence instead.
ALTER TABLE ledger_entries
    ADD COLUMN entry_sequence BIGINT;

WITH ordered_entries AS (
    SELECT id, ROW_NUMBER() OVER (ORDER BY created_at ASC, id ASC) AS sequence_value
    FROM ledger_entries
)
UPDATE ledger_entries le
SET entry_sequence = ordered_entries.sequence_value
FROM ordered_entries
WHERE ordered_entries.id = le.id;

CREATE SEQUENCE ledger_entries_entry_sequence_seq
    OWNED BY ledger_entries.entry_sequence;

SELECT setval(
    'ledger_entries_entry_sequence_seq',
    COALESCE((SELECT MAX(entry_sequence) FROM ledger_entries), 0) + 1,
    false
);

ALTER TABLE ledger_entries
    ALTER COLUMN entry_sequence SET DEFAULT nextval('ledger_entries_entry_sequence_seq'),
    ALTER COLUMN entry_sequence SET NOT NULL;

CREATE UNIQUE INDEX uq_ledger_entries_entry_sequence
    ON ledger_entries(entry_sequence);

CREATE INDEX idx_ledger_entries_account_entry_sequence
    ON ledger_entries(account_id, entry_sequence DESC);

-- One financial effect of each type per transfer. This is a database-level
-- guard behind the terminal-state check in the liquidation service.
CREATE UNIQUE INDEX uq_ledger_entries_transfer_entry_type
    ON ledger_entries(transfer_id, entry_type);

-- Processed-message retention.
ALTER TABLE processed_messages
    ADD COLUMN expires_at TIMESTAMPTZ;

UPDATE processed_messages
SET expires_at = processed_at + INTERVAL '30 days'
WHERE expires_at IS NULL;

ALTER TABLE processed_messages
    ALTER COLUMN expires_at SET NOT NULL;

CREATE INDEX idx_processed_messages_expires_at
    ON processed_messages(expires_at);

-- Auditable ledger reconciliation trail.
CREATE TABLE ledger_reconciliation_runs (
    id UUID PRIMARY KEY,
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    accounts_checked INTEGER NOT NULL DEFAULT 0,
    divergences_found INTEGER NOT NULL DEFAULT 0,
    status VARCHAR(20) NOT NULL,
    CONSTRAINT chk_ledger_reconciliation_runs_status CHECK (status IN ('RUNNING', 'COMPLETED')),
    CONSTRAINT chk_ledger_reconciliation_runs_counts CHECK (accounts_checked >= 0 AND divergences_found >= 0)
);

CREATE TABLE ledger_reconciliation_divergences (
    id UUID PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES ledger_reconciliation_runs(id),
    account_id UUID NOT NULL REFERENCES accounts(id),
    calculated_balance NUMERIC(19,4) NOT NULL,
    last_running_balance NUMERIC(19,4) NOT NULL,
    difference NUMERIC(19,4) NOT NULL,
    detected_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_ledger_reconciliation_divergences_run_id
    ON ledger_reconciliation_divergences(run_id);

CREATE INDEX idx_ledger_reconciliation_divergences_account_id
    ON ledger_reconciliation_divergences(account_id);
