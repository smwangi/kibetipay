-- A customer asks a chosen agent for a loan: product and amount within their own limit. The agent
-- turns it into an offer (which the customer still accepts after seeing the full terms) or declines
-- it. A PENDING request past expires_at counts as expired and is marked EXPIRED lazily.
CREATE TABLE lending_loan_request (
    id               UUID        PRIMARY KEY,
    borrower_id      VARCHAR(64) NOT NULL,
    agent_id         UUID        NOT NULL,      -- no FK: agent lives in another module
    agent_user_id    VARCHAR(64) NOT NULL,
    product_code     VARCHAR(32) NOT NULL REFERENCES lending_product (code),
    principal_minor  BIGINT      NOT NULL CHECK (principal_minor > 0),
    currency         CHAR(3)     NOT NULL,
    status           VARCHAR(9)  NOT NULL CHECK (status IN ('PENDING', 'OFFERED', 'DECLINED', 'CANCELLED', 'EXPIRED')),
    requested_at     TIMESTAMPTZ NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    decided_at       TIMESTAMPTZ,
    loan_id          UUID        REFERENCES lending_loan (id),
    CONSTRAINT ck_request_offer CHECK ((status = 'OFFERED') = (loan_id IS NOT NULL))
);

-- One waiting request per customer: asking a second agent means cancelling the first.
CREATE UNIQUE INDEX ux_request_one_pending ON lending_loan_request (borrower_id) WHERE status = 'PENDING';
CREATE INDEX ix_request_borrower ON lending_loan_request (borrower_id, requested_at DESC);
CREATE INDEX ix_request_agent ON lending_loan_request (agent_id, status, requested_at DESC);
