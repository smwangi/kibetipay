package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@Tag("financial")
class RepaymentReceiptMigrationIntegrationTest {

    @Test
    void v20BackfillsOnlyASoleRepaymentOnARepaidLoan() {
        try (var postgres = new TestcontainersConfig().postgres()) {
            postgres.start();
            var dataSource = new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            Flyway.configure().dataSource(dataSource).target("19").load().migrate();

            var jdbc = JdbcClient.create(dataSource);
            jdbc.sql("""
                    INSERT INTO lending_loan (
                        id, borrower_id, agent_id, agent_user_id, product_code, principal_minor, interest_minor,
                        fee_minor, currency, status, idempotency_key, applied_at, interest_bps_snapshot,
                        fee_bps_snapshot, tenor_days_snapshot, installments_snapshot, penalty_bps_per_day_snapshot)
                    SELECT gen_random_uuid(), borrower, gen_random_uuid(), 'agent', 'SOKO-28', 100000, 10000,
                           3000, 'KES', status, borrower, now(), 1000, 300, 28, 4, 10
                    FROM (VALUES ('payoff', 'REPAID'), ('partial', 'ACTIVE'), ('multiple', 'REPAID'))
                        AS loans(borrower, status)
                    """).update();
            jdbc.sql("""
                    INSERT INTO lending_repayment (
                        id, loan_id, reference, payer_id, channel, amount_minor, penalty_minor, fee_minor,
                        interest_minor, principal_minor, created_at)
                    SELECT gen_random_uuid(), l.id, ref, borrower, 'WALLET', fee + interest + principal,
                           0, fee, interest, principal, now()
                    FROM (VALUES ('payoff', 'sole-payoff', 3000, 10000, 100000),
                                 ('partial', 'partial', 3000, 10000, 50000),
                                 ('multiple', 'first', 3000, 10000, 50000),
                                 ('multiple', 'last', 0, 0, 50000))
                        AS payments(borrower, ref, fee, interest, principal)
                    JOIN lending_loan l ON l.borrower_id = borrower
                    """).update();

            Flyway.configure().dataSource(dataSource).target("20").load().migrate();

            record Snapshot(String reference, Long outstandingMinor, Boolean loanClosed) {}
            assertThat(jdbc.sql("SELECT reference, outstanding_minor, loan_closed FROM lending_repayment")
                    .query(Snapshot.class)
                    .list()).containsExactlyInAnyOrder(
                            new Snapshot("sole-payoff", 0L, true),
                            new Snapshot("partial", null, null),
                            new Snapshot("first", null, null),
                            new Snapshot("last", null, null));
        }
    }
}
