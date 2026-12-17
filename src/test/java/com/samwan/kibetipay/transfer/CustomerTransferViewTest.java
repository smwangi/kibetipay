package com.samwan.kibetipay.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.transfer.TransferQueries.CustomerTransferView;
import com.samwan.kibetipay.transfer.TransferQueries.TransferView;
import com.samwan.kibetipay.wallet.WalletApi.InsufficientFundsException;
import com.samwan.kibetipay.wallet.WalletApi.Refusal;
import com.samwan.kibetipay.wallet.WalletApi.WalletNotFoundException;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CustomerTransferViewTest {

    private static TransferView transfer(TransferStatus status, Integer score, String reason) {
        return new TransferView(UUID.randomUUID(), "KP7H3QX9M2AB", "alice", "bob", "100.00", "KES", "lunch",
                status, score, reason, Instant.now(), Instant.now());
    }

    @Test
    void customerViewHasNoRiskFields() {
        var names = Arrays.stream(CustomerTransferView.class.getRecordComponents()).map(RecordComponent::getName);
        assertThat(names).doesNotContain("riskScore", "failureReason");
    }

    @Test
    void riskRejectionNeverRevealsWhichRulesFired() {
        var view = CustomerTransferView.of(transfer(TransferStatus.REJECTED, 91, "risk_rejected: velocity_exceeded, new_recipient_large"));
        assertThat(view.statusMessage()).contains("declined after a security check")
                .doesNotContain("velocity").doesNotContain("91").doesNotContain("risk_rejected");
    }

    @Test
    void analystNotesStayInternal() {
        var view = CustomerTransferView.of(transfer(TransferStatus.REJECTED, null, "declined_by_analyst: matches mule pattern"));
        assertThat(view.statusMessage()).doesNotContain("mule").doesNotContain("analyst");
    }

    @Test
    void ledgerFailuresGetPlainLanguage() {
        // The code the wallet really raises, not a copy of it: a rename on either side fails here.
        String insufficient = new InsufficientFundsException("alice", Money.of(100_00, "KES")).code();
        String notFound = new WalletNotFoundException("bob", "KES").code();

        assertThat(failedMessage(insufficient)).contains("balance was too low").contains("No money left your wallet");
        assertThat(failedMessage(notFound)).contains("wallet could not be found");
        assertThat(failedMessage(Refusal.WALLET_FROZEN.code())).doesNotContain("frozen").contains("could not be completed");
        assertThat(CustomerTransferView.of(transfer(TransferStatus.COMPLETED, 5, null)).statusMessage()).isNull();
    }

    @ParameterizedTest
    @EnumSource(Refusal.class)
    void everyWalletRefusalSaysNoMoneyMovedAndNeverShowsTheCode(Refusal refusal) {
        assertThat(failedMessage(refusal.code())).contains("No money left your wallet").doesNotContain(refusal.code());
    }

    @Test
    void unknownOrMissingFailureCodesGetTheGenericMessage() {
        assertThat(failedMessage("ledger_code_from_2025")).contains("could not be completed");
        assertThat(failedMessage(null)).contains("could not be completed");
    }

    private static String failedMessage(String code) {
        return CustomerTransferView.of(transfer(TransferStatus.FAILED, 5, code)).statusMessage();
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = "COMPLETED", mode = EnumSource.Mode.EXCLUDE)
    void everyUnfinishedOutcomeIsExplained(TransferStatus status) {
        assertThat(TransferQueries.customerMessage(status, null)).isNotBlank();
    }

    @Test
    void missingStatusFailsLoudlyInsteadOfHidingTheMessage() {
        assertThatThrownBy(() -> TransferQueries.customerMessage(null, null)).isInstanceOf(NullPointerException.class);
    }
}
