package com.samwan.kibetipay.wallet.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.shared.money.CurrencyRegistry;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("financial")
class PlatformCurrencyPostgresTest {
    @Test
    void initializesUsdAndRejectsChangingAnEstablishedBook() {
        try (var postgres = new TestcontainersConfig().postgres()) {
            postgres.start();
            var dataSource = new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            Flyway.configure().dataSource(dataSource).load().migrate();

            verifyCurrencyInitialization(dataSource);
        }
    }

    private void verifyCurrencyInitialization(DataSource dataSource) {
        var jdbc = JdbcClient.create(dataSource);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var usd = new PlatformCurrencyInitializer(jdbc, new LedgerProperties("USD", null), transactions,
                new CurrencyRegistry(List.of("USD")));
        transactions.executeWithoutResult(s -> usd.initialize());
        transactions.executeWithoutResult(s -> usd.initialize());

        assertThat(jdbc.sql("SELECT owner_id FROM wallet_account WHERE type = 'SYSTEM' AND currency = 'USD'")
                .query(String.class).list())
                .containsExactlyInAnyOrder(
                        "system:float",
                        "system:lending-pool",
                        "system:interest-income",
                        "system:fee-income",
                        "system:penalty-income",
                        "system:commission-expense",
                        "system:suspense");

        var tzs = new PlatformCurrencyInitializer(jdbc, new LedgerProperties("TZS", null), transactions,
                new CurrencyRegistry(List.of("TZS")));
        assertThatThrownBy(() -> transactions.executeWithoutResult(s -> tzs.initialize()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.sql("SELECT currency FROM wallet_platform_currency WHERE singleton = true")
                .query(String.class).single().trim()).isEqualTo("USD");
    }
}
