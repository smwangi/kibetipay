ALTER TABLE lending_repayment
    ADD COLUMN outstanding_minor BIGINT,
    ADD COLUMN loan_closed BOOLEAN,
    ADD CONSTRAINT ck_repayment_snapshot CHECK (
        (outstanding_minor IS NULL AND loan_closed IS NULL)
        OR (outstanding_minor IS NOT NULL AND outstanding_minor >= 0
            AND loan_closed IS NOT NULL AND loan_closed = (outstanding_minor = 0))
    );

-- A single payment on a repaid loan necessarily closed it. Ordering earlier payments
-- by timestamp cannot reconstruct intervening daily penalties.
UPDATE lending_repayment r
SET outstanding_minor = 0, loan_closed = TRUE
FROM lending_loan l
WHERE r.loan_id = l.id AND l.status = 'REPAID'
  AND NOT EXISTS (
      SELECT 1 FROM lending_repayment other WHERE other.loan_id = r.loan_id AND other.id <> r.id
  );
