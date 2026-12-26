package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@Tag("financial")
class ReconciliationUpgradeIntegrationTest {

    @Test
    void upgradeFromDisputesBeforeReconciliationCases(@TempDir Path previousRelease) throws IOException {
        // The V25 release shipped without V24. A clean migration to target 25 would hide this gap.
        try (var migrations = Files.list(Path.of("src/main/resources/db/migration"))) {
            for (var file : migrations.toList()) {
                String name = file.getFileName().toString();
                if (name.matches("V([1-9]|1[0-9]|20|23|25)__.*\\.sql")) {
                    Files.copy(file, previousRelease.resolve(name));
                }
            }
        }
        try (var postgres = new TestcontainersConfig().postgres()) {
            postgres.start();
            var source = new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var initial = Flyway.configure().dataSource(source)
                    .locations("filesystem:" + previousRelease).load().migrate();
            assertThat(initial.migrationsExecuted).isEqualTo(22);
            var jdbc = JdbcClient.create(source);
            assertThat(jdbc.sql("SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1")
                    .query(String.class).single()).isEqualTo("25");

            var strict = Flyway.configure().dataSource(source).target("26").load();
            assertThatThrownBy(strict::migrate).isInstanceOf(FlywayValidateException.class)
                    .hasMessageContaining("Detected resolved migration not applied to database: 24");
            Flyway.configure().dataSource(source).target("26").outOfOrder(true).load().migrate();
            assertThat(jdbc.sql("""
                            SELECT version FROM flyway_schema_history
                            WHERE version IN ('24', '25', '26') AND success ORDER BY installed_rank
                            """).query(String.class).list()).containsExactly("25", "24", "26");
            assertThat(strict.migrate().migrationsExecuted).isZero();
            assertThat(jdbc.sql("""
                            SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'
                            AND table_name IN ('wallet_reconciliation_case', 'wallet_reconciliation_event',
                                               'transfer_dispute', 'admin_request_audit')
                            """).query(String.class).list()).hasSize(4);
        }
    }
}
