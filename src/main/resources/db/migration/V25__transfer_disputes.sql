-- Each step happens at most once. Keep its actor, key, reason and time on the case.
CREATE TABLE transfer_dispute (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL UNIQUE REFERENCES transfer (id),
    status VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'CLAIMED', 'RESOLVED')),
    opened_by VARCHAR(64) NOT NULL,
    open_key VARCHAR(64) NOT NULL,
    open_reason VARCHAR(500) NOT NULL CHECK (btrim(open_reason) <> ''),
    opened_at TIMESTAMPTZ NOT NULL,
    claimed_by VARCHAR(64),
    claim_key VARCHAR(64),
    claim_reason VARCHAR(500) CHECK (btrim(claim_reason) <> ''),
    claimed_at TIMESTAMPTZ,
    resolved_by VARCHAR(64),
    resolve_key VARCHAR(64),
    resolution_reason VARCHAR(500) CHECK (btrim(resolution_reason) <> ''),
    resolved_at TIMESTAMPTZ,
    UNIQUE (opened_by, open_key),
    UNIQUE (claimed_by, claim_key),
    UNIQUE (resolved_by, resolve_key),
    CHECK (resolved_by = claimed_by),
    CHECK (num_nonnulls(claimed_by, claim_key, claim_reason, claimed_at)
        = CASE WHEN status = 'OPEN' THEN 0 ELSE 4 END),
    CHECK (num_nonnulls(resolved_by, resolve_key, resolution_reason, resolved_at)
        = CASE WHEN status = 'RESOLVED' THEN 4 ELSE 0 END)
);

CREATE INDEX ix_transfer_dispute_queue ON transfer_dispute (status, opened_at DESC, id DESC);
