-- The agent a customer would like to use by default. A convenience, not a lock: it is filled in
-- first when they request a loan, and they can pick another agent or remove it at any time.
-- Only the customer sees it; agents aren't told who prefers them.
CREATE TABLE lending_preferred_agent (
    borrower_id  VARCHAR(64) PRIMARY KEY,
    agent_id     UUID        NOT NULL,      -- no FK: agent lives in another module
    updated_at   TIMESTAMPTZ NOT NULL
);
