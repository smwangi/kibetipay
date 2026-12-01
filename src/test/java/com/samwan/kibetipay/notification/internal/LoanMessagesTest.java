package com.samwan.kibetipay.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.shared.money.Money;
import org.junit.jupiter.api.Test;

class LoanMessagesTest {

    @Test
    void namesProductAndAmountNotTheLoanId() {
        assertThat(LoanMessages.offered("Soko 4-week loan", "KES 3,000.00"))
                .isEqualTo("You have an offer for a Soko 4-week loan of KES 3,000.00. Review the terms before you accept or decline.");
        assertThat(LoanMessages.disbursed("Soko 4-week loan", "KES 3,000.00"))
                .isEqualTo("Your Soko 4-week loan of KES 3,000.00 has been paid into your wallet.");
        assertThat(LoanMessages.repaymentReceived("Soko 4-week loan", "KES 850.00"))
                .isEqualTo("We received your repayment of KES 850.00 for your Soko 4-week loan.");
        assertThat(LoanMessages.repaid("Biashara 3-month loan"))
                .isEqualTo("Your Biashara 3-month loan is fully repaid. Thank you!");
        assertThat(LoanMessages.declinedByBorrower("Soko 4-week loan")).isEqualTo("You declined the Soko 4-week loan offer.");
        assertThat(LoanMessages.declined("Soko 4-week loan")).isEqualTo("Your application for a Soko 4-week loan was not approved.");
    }

    @Test
    void staysCorrectWhenTheLoanCannotBeLookedUp() {
        assertThat(LoanMessages.offered(null, null))
                .isEqualTo("You have an offer for a loan. Review the terms before you accept or decline.");
        assertThat(LoanMessages.disbursed(null, null)).isEqualTo("Your loan has been paid into your wallet.");
        assertThat(LoanMessages.repaymentReceived(" ", null)).isEqualTo("We received your repayment for your loan.");
    }

    @Test
    void amountsAreGroupedWithTheCurrencysDecimals() {
        assertThat(Amounts.display(Money.of(300_000_00, "KES"))).isEqualTo("KES 300,000.00");
        assertThat(Amounts.display(Money.of(85_050, "KES"))).isEqualTo("KES 850.50");
        assertThat(Amounts.display("3000.00", "KES")).isEqualTo("KES 3,000.00");
        assertThat(Amounts.display("not-a-number", "KES")).isNull();
        assertThat(Amounts.display(null, "KES")).isNull();
    }
}
