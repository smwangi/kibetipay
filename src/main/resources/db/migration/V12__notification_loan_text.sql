-- Loan notifications used to name the internal loan id ("Your repayment for loan 01a1fc11-... was
-- received."). New messages name the product and amount instead (LendingNotifications). Rewrite the
-- existing ones that contain an id; old rows don't record the product or amount, so the wording is
-- generic. Rows without an id (already customer-friendly) are left alone.
UPDATE notification_message
SET message = CASE kind
        WHEN 'LOAN_OFFERED' THEN 'You have a loan offer. Review the terms before you accept or decline.'
        WHEN 'LOAN_DISBURSED' THEN 'Your loan has been paid into your wallet.'
        WHEN 'LOAN_DECLINED' THEN
            CASE WHEN message LIKE 'You declined%' THEN 'You declined the loan offer.'
                 ELSE 'Your loan application was not approved.' END
        WHEN 'REPAYMENT_RECEIVED' THEN 'We received your loan repayment.'
        WHEN 'LOAN_REPAID' THEN 'Your loan is fully repaid. Thank you!'
    END
WHERE kind IN ('LOAN_OFFERED', 'LOAN_DISBURSED', 'LOAN_DECLINED', 'REPAYMENT_RECEIVED', 'LOAN_REPAID')
  AND message ~ '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';
