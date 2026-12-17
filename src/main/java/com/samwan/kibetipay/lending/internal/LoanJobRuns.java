package com.samwan.kibetipay.lending.internal;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** The date row is both the checkpoint and the lock shared by scheduled and manual workers. */
@Component
class LoanJobRuns {

    record Run(LocalDate runDate, String status, UUID lastLoanId, int newlyOverdue, int penalised, int defaulted,
               int failures, String lastError, OffsetDateTime startedAt, OffsetDateTime lastFailedAt,
               OffsetDateTime completedAt) {
        boolean closed() {
            return status.equals("COMPLETED") || status.equals("LEGACY_REVIEW");
        }
    }

    private final JdbcClient jdbc;

    LoanJobRuns(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Run> history(LocalDate before) {
        return jdbc.sql("""
                SELECT * FROM lending_job_run WHERE job_name = 'loan-eod'
                  AND run_date < coalesce(cast(:before AS date), 'infinity'::date)
                ORDER BY run_date DESC LIMIT 50
                """).param("before", before).query(Run.class).list();
    }

    List<LocalDate> pending(LocalDate through, LocalDate today) {
        // Only a verified completion is a high-water mark. Older claim-only rows may have gaps.
        return jdbc.sql("""
                WITH bounds AS (
                    SELECT coalesce(max(run_date) FILTER (WHERE status = 'COMPLETED') + 1,
                        least(:today, :through, min(run_date), (
                            SELECT min(i.due_date) + 1 FROM lending_installment i
                            JOIN lending_loan l ON l.id = i.loan_id
                            WHERE i.status <> 'PAID' AND l.status IN ('ACTIVE', 'DEFAULTED')
                        ))) AS first_day
                    FROM lending_job_run WHERE job_name = 'loan-eod' AND run_date <= :through
                )
                SELECT first_day + n AS business_date
                FROM bounds, generate_series(0, :through - first_day) AS n
                WHERE NOT EXISTS (
                    SELECT 1 FROM lending_job_run
                    WHERE job_name = 'loan-eod' AND run_date = first_day + n AND status = 'LEGACY_REVIEW'
                )
                UNION
                -- A manual backfill may have started behind the latest scheduled completion.
                SELECT run_date FROM lending_job_run
                WHERE job_name = 'loan-eod' AND run_date <= :through AND status IN ('RUNNING', 'FAILED')
                ORDER BY business_date
                """).param("through", through).param("today", today).query(LocalDate.class).list();
    }

    void start(LocalDate date) {
        jdbc.sql("""
                INSERT INTO lending_job_run (job_name, run_date, status)
                VALUES ('loan-eod', :date, 'RUNNING') ON CONFLICT DO NOTHING
                """).param("date", date).update();
    }

    Run lock(LocalDate date) {
        return jdbc.sql("SELECT * FROM lending_job_run WHERE job_name = 'loan-eod' AND run_date = :date FOR UPDATE")
                .param("date", date).query(Run.class).single();
    }

    void advance(LocalDate date, UUID loanId, Loan.DailyChanges changes) {
        jdbc.sql("""
                UPDATE lending_job_run SET status = 'RUNNING', last_loan_id = :id,
                    newly_overdue = newly_overdue + :overdue, penalised = penalised + :penalised,
                    defaulted = defaulted + :defaulted
                WHERE job_name = 'loan-eod' AND run_date = :date
                """).param("id", loanId).param("date", date).param("overdue", changes.newlyOverdue())
                .param("penalised", changes.penalised()).param("defaulted", changes.defaulted() ? 1 : 0).update();
    }

    void complete(LocalDate date) {
        jdbc.sql("""
                UPDATE lending_job_run SET status = 'COMPLETED', completed_at = now()
                WHERE job_name = 'loan-eod' AND run_date = :date
                """).param("date", date).update();
    }

    void failed(LocalDate date, RuntimeException failure) {
        jdbc.sql("""
                UPDATE lending_job_run
                SET status = CASE WHEN status = 'COMPLETED' THEN status ELSE 'FAILED' END,
                    failures = failures + 1, last_failed_at = now(), last_error = :error
                WHERE job_name = 'loan-eod' AND run_date = :date AND status IN ('RUNNING', 'FAILED', 'COMPLETED')
                """).param("date", date).param("error", failure.getClass().getSimpleName()).update();
    }
}
