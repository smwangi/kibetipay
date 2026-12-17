-- Run only on a disposable restore. Match LedgerReconciliation without logging account data.
BEGIN READ ONLY;
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM wallet_platform_currency p JOIN wallet_account a USING (currency)
        WHERE a.type = 'SYSTEM' AND a.owner_id = 'system:float'
    ) THEN
        RAISE EXCEPTION 'Missing operating currency or float account';
    END IF;

    IF EXISTS (
        SELECT j.id FROM wallet_journal j LEFT JOIN wallet_ledger_entry e ON e.journal_id = j.id
        GROUP BY j.id
        HAVING count(e.id) < 2 OR count(DISTINCT e.currency) <> 1
            OR sum(CASE WHEN e.direction = 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END) <> 0
    ) THEN
        RAISE EXCEPTION 'Invalid journal';
    END IF;

    -- Wallets (including V2/V3 system wallets) open at zero; never infer an opening
    -- balance from the first stored balance_after, which could conceal missing entries.
    IF EXISTS (
        SELECT a.id FROM wallet_account a LEFT JOIN wallet_ledger_entry e ON e.wallet_id = a.id
        GROUP BY a.id
        HAVING bool_or(e.currency <> a.currency)
            OR a.balance_minor <> coalesce(sum(
                CASE WHEN e.direction = 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END
            ), 0)
    ) THEN
        RAISE EXCEPTION 'Wallet currency or balance mismatch';
    END IF;

    IF EXISTS (SELECT currency FROM wallet_account GROUP BY currency HAVING sum(balance_minor) <> 0) THEN
        RAISE EXCEPTION 'Trial balance mismatch';
    END IF;
END $$;

SELECT 'journals=' || (SELECT count(*) FROM wallet_journal)
    || ' entries=' || (SELECT count(*) FROM wallet_ledger_entry)
    || ' wallets=' || (SELECT count(*) FROM wallet_account);
COMMIT;
