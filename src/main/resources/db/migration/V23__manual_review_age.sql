ALTER TABLE lending_loan ADD COLUMN review_started_at TIMESTAMPTZ;

-- Existing applications may have waited for borrower consent before entering review.
UPDATE lending_loan SET review_started_at = statement_timestamp() WHERE status = 'IN_REVIEW';

CREATE INDEX ix_lending_review_age ON lending_loan (review_started_at) WHERE status = 'IN_REVIEW';
CREATE INDEX ix_transfer_review_age ON transfer (updated_at) WHERE status = 'IN_REVIEW';
