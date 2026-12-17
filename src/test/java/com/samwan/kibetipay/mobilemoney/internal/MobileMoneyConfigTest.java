package com.samwan.kibetipay.mobilemoney.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway;
import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway.CollectionRequest;
import com.samwan.kibetipay.shared.money.Money;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Proves the @Fallback contract with a tiny context: no database, no web server, milliseconds. */
class MobileMoneyConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(JdbcClient.class, () -> mock(JdbcClient.class))
            .withUserConfiguration(MobileMoneyConfig.class);

    @Test
    void simulatorIsInjectedWhenNoRealGatewayExists() {
        runner.run(ctx -> assertThat(ctx.getBean(MobileMoneyGateway.class).provider()).isEqualTo("simulator"));
    }

    @Test
    void realGatewayWinsWithoutAmbiguity() {
        runner.withBean("daraja", MobileMoneyGateway.class, FakeDaraja::new).run(ctx -> {
            assertThat(ctx.getBeansOfType(MobileMoneyGateway.class)).hasSize(2);           // both exist...
            assertThat(ctx.getBean(MobileMoneyGateway.class).provider()).isEqualTo("fake-daraja"); // ...one wins
        });
    }

    @Test
    void acceptsInternationalNumbersAndRejectsMalformedNumbers() {
        var usd = Money.of(100, "USD");
        var tzs = Money.of(100, "TZS");
        assertThat(new CollectionRequest("us", "12025550123", usd, "wallet", "deposit").msisdn())
                .isEqualTo("12025550123");
        assertThat(new CollectionRequest("tz", "255712345678", tzs, "wallet", "deposit").msisdn())
                .isEqualTo("255712345678");
        assertThatThrownBy(() -> new CollectionRequest("invalid", "+12025550123", usd, "wallet", "deposit"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void masksShortestAcceptedInternationalNumbers() {
        assertThat(SimulatedMobileMoneyGateway.mask("12345678")).isEqualTo("12***678");
        assertThat(SimulatedMobileMoneyGateway.mask("123456789")).isEqualTo("12***789");
    }

    static class FakeDaraja implements MobileMoneyGateway {
        @Override
        public String provider() {
            return "fake-daraja";
        }

        @Override
        public Requested requestCollection(CollectionRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CollectionReport> collectionStatus(String idempotencyKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Requested requestPayout(PayoutRequest request) {
            throw new UnsupportedOperationException();
        }
    }
}
