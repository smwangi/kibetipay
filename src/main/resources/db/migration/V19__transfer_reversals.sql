CREATE TABLE transfer_reversal (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES transfer (id),
    original_journal_id UUID NOT NULL,
    requested_by VARCHAR(64) NOT NULL,
    request_key VARCHAR(64) NOT NULL,
    reason VARCHAR(500) NOT NULL CHECK (btrim(reason) <> ''),
    requested_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'REJECTED', 'COMPLETED')),
    decided_by VARCHAR(64),
    decision_key VARCHAR(64),
    decision_reason VARCHAR(500),
    decided_at TIMESTAMPTZ,
    journal_id UUID UNIQUE,
    UNIQUE (requested_by, request_key),
    UNIQUE (decided_by, decision_key),
    CHECK (lower(requested_by) <> lower(decided_by)),
    CHECK (original_journal_id <> journal_id),
    CHECK ((status = 'COMPLETED') = (journal_id IS NOT NULL)),
    CHECK (
        (status = 'PENDING' AND decided_by IS NULL AND decision_key IS NULL
            AND decision_reason IS NULL AND decided_at IS NULL)
        OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decision_key IS NOT NULL
            AND decision_reason IS NOT NULL AND btrim(decision_reason) <> '' AND decided_at IS NOT NULL)
    )
);

-- Rejection closes that request only. A posting closes the transfer to further corrections.
CREATE UNIQUE INDEX ux_transfer_reversal_active ON transfer_reversal (transfer_id)
    WHERE status IN ('PENDING', 'COMPLETED');
CREATE INDEX ix_transfer_reversal_queue ON transfer_reversal (requested_at, id) WHERE status = 'PENDING';
