CREATE TABLE wallet_reconciliation_case (
    id UUID PRIMARY KEY,
    check_name TEXT NOT NULL CHECK (check_name IN
        ('unbalanced_journal', 'balance_drift', 'entry_currency', 'trial_balance')),
    opened_at TIMESTAMPTZ NOT NULL,
    last_checked_at TIMESTAMPTZ NOT NULL,
    mismatches BIGINT NOT NULL CHECK (mismatches >= 0),
    owner TEXT CHECK (btrim(owner) <> ''),
    claimed_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    CHECK ((owner IS NULL) = (claimed_at IS NULL)),
    CHECK (closed_at IS NULL OR (owner IS NOT NULL AND mismatches = 0 AND closed_at = last_checked_at))
);

CREATE UNIQUE INDEX ux_wallet_reconciliation_open ON wallet_reconciliation_case (check_name)
    WHERE closed_at IS NULL;
CREATE INDEX ix_wallet_reconciliation_closed ON wallet_reconciliation_case (opened_at DESC, id DESC)
    WHERE closed_at IS NOT NULL;

CREATE TABLE wallet_reconciliation_event (
    sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    case_id UUID NOT NULL REFERENCES wallet_reconciliation_case (id),
    occurred_at TIMESTAMPTZ NOT NULL,
    action TEXT NOT NULL,
    mismatches BIGINT NOT NULL CHECK (mismatches >= 0),
    actor TEXT,
    reason VARCHAR(500),
    CHECK (
        (action IN ('OPENED', 'RECHECKED') AND actor IS NULL AND reason IS NULL)
        OR (action IN ('CLAIMED', 'CLOSE_REFUSED', 'CLOSED') AND actor IS NOT NULL
            AND btrim(actor) <> '' AND reason IS NOT NULL AND btrim(reason) <> '')
    ),
    CHECK (action <> 'CLOSED' OR mismatches = 0),
    CHECK (action NOT IN ('OPENED', 'CLOSE_REFUSED') OR mismatches > 0)
);

CREATE INDEX ix_wallet_reconciliation_history ON wallet_reconciliation_event (case_id, sequence DESC);
