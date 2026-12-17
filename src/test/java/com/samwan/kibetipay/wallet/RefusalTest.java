package com.samwan.kibetipay.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.wallet.WalletApi.Refusal;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class RefusalTest {

    /**
     * The codes are a public contract: stored in transfer.failure_reason, returned in API errors
     * and switched on by the web client (web/src/lib/api.ts). The literals here are the contract;
     * change one only together with every client.
     */
    @Test
    void codesAreStable() {
        assertThat(Arrays.stream(Refusal.values()).map(Refusal::code)).containsExactly(
                "insufficient_funds", "wallet_not_found", "wallet_frozen", "self_transfer", "currency_mismatch");
    }

    @ParameterizedTest
    @EnumSource(Refusal.class)
    void fromCodeRoundTrips(Refusal refusal) {
        assertThat(Refusal.fromCode(refusal.code())).contains(refusal);
    }

    @Test
    void fromCodeIsLenientForUnknownAndMissingCodes() {
        assertThat(Refusal.fromCode("ledger_code_from_2025")).isEmpty();
        assertThat(Refusal.fromCode(null)).isEmpty();
    }
}
