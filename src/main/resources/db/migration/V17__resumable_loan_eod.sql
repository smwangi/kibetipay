-- A pre-upgrade claim is not proof of completion. Never replay it automatically.
ALTER TABLE lending_job_run
    ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'LEGACY_REVIEW'
        CHECK (status IN ('LEGACY_REVIEW', 'RUNNING', 'FAILED', 'COMPLETED')),
    ADD COLUMN last_loan_id UUID,
    ADD COLUMN newly_overdue INT NOT NULL DEFAULT 0,
    ADD COLUMN penalised INT NOT NULL DEFAULT 0,
    ADD COLUMN defaulted INT NOT NULL DEFAULT 0,
    ADD COLUMN failures INT NOT NULL DEFAULT 0,
    ADD COLUMN last_error TEXT,
    ADD COLUMN last_failed_at TIMESTAMPTZ,
    ADD COLUMN completed_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_lending_job_completion CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL));
