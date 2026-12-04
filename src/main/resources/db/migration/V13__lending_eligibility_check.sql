-- An agent may see a customer's borrowing limit, and offer them a loan, only after the customer allows
-- it. Each row is one request: PENDING until the customer answers or respond_by passes, then APPROVED
-- (the agent may see the limit until access_until) or DENIED. A PENDING row past respond_by is
-- treated as expired and is marked EXPIRED when the agent asks again.
CREATE TABLE lending_eligibility_check (
    id             UUID        PRIMARY KEY,
    agent_id       UUID        NOT NULL,      -- no FK: agent lives in another module
    agent_user_id  VARCHAR(64) NOT NULL,
    borrower_id    VARCHAR(64) NOT NULL,
    status         VARCHAR(8)  NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'DENIED', 'EXPIRED')),
    requested_at   TIMESTAMPTZ NOT NULL,
    respond_by     TIMESTAMPTZ NOT NULL,
    decided_at     TIMESTAMPTZ,
    access_until   TIMESTAMPTZ,
    CONSTRAINT ck_eligibility_decision CHECK (
        (status IN ('PENDING', 'EXPIRED') AND decided_at IS NULL AND access_until IS NULL) OR
        (status = 'DENIED' AND decided_at IS NOT NULL AND access_until IS NULL) OR
        (status = 'APPROVED' AND decided_at IS NOT NULL AND access_until IS NOT NULL))
);

-- At most one open request per agent and customer, so an agent can't flood a customer's inbox.
CREATE UNIQUE INDEX ux_eligibility_one_pending ON lending_eligibility_check (agent_id, borrower_id)
    WHERE status = 'PENDING';
CREATE INDEX ix_eligibility_borrower ON lending_eligibility_check (borrower_id, requested_at DESC);
CREATE INDEX ix_eligibility_agent_borrower ON lending_eligibility_check (agent_id, borrower_id, requested_at DESC);
