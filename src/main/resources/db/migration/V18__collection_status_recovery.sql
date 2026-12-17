ALTER TABLE mobilemoney_collection
    ADD COLUMN automatic_checks INTEGER NOT NULL DEFAULT 0 CHECK (automatic_checks >= 0),
    ADD COLUMN last_automatic_check_at TIMESTAMPTZ;

-- Independent simulator evidence. Never infer acceptance from pre-upgrade local requests.
CREATE TABLE mobilemoney_simulated_collection (
    request_key TEXT PRIMARY KEY,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency CHAR(3) NOT NULL,
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('PENDING', 'REJECTED', 'SUCCEEDED', 'FAILED')),
    receipt VARCHAR(100),
    CHECK ((outcome = 'SUCCEEDED') = (receipt IS NOT NULL))
);
