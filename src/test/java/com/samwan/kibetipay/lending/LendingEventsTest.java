package com.samwan.kibetipay.lending;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.samwan.kibetipay.lending.LendingEvents.LoanDefaulted;
import com.samwan.kibetipay.lending.LendingEvents.RepaymentReceived;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Spec 001: every lending event with an amount carries its currency. */
class LendingEventsTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void repaymentNeedsACurrency(String currency) {
        assertThatIllegalArgumentException().isThrownBy(() -> new RepaymentReceived(UUID.randomUUID(),
                UUID.randomUUID(), "alice", "WALLET", 850_00, currency, Instant.now()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void defaultNeedsACurrency(String currency) {
        assertThatIllegalArgumentException().isThrownBy(() -> new LoanDefaulted(UUID.randomUUID(), "alice",
                UUID.randomUUID(), 1_200_00, currency, Instant.now()));
    }

    @Test
    void keepsTheCurrencyItWasGiven() {
        assertThat(new RepaymentReceived(UUID.randomUUID(), UUID.randomUUID(), "alice", "WALLET", 850_00, "USD",
                Instant.now()).currency()).isEqualTo("USD");
        assertThat(new LoanDefaulted(UUID.randomUUID(), "alice", UUID.randomUUID(), 1_200_00, "USD",
                Instant.now()).currency()).isEqualTo("USD");
    }
}
