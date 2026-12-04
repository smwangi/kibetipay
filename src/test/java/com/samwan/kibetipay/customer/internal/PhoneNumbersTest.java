package com.samwan.kibetipay.customer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PhoneNumbersTest {

    @ParameterizedTest
    @ValueSource(strings = {"0712345678", "0712 345 678", "712345678", "+254712345678", "254712345678",
            "00254712345678", "+254 712-345-678"})
    void kenyanNumbersInAnyCommonFormAreTheSameNumber(String input) {
        assertThat(PhoneNumbers.normalize(input)).contains("254712345678");
    }

    @Test
    void safaricomOneSeriesAndForeignNumbers() {
        assertThat(PhoneNumbers.normalize("0110 123 456")).contains("254110123456");
        assertThat(PhoneNumbers.normalize("+256772123456")).contains("256772123456");
    }

    @ParameterizedTest
    @ValueSource(strings = {"bob", "alice-2", "12345", "0812345678x", "", "+"})
    void usernamesAndNonsenseAreNotPhoneNumbers(String input) {
        assertThat(PhoneNumbers.normalize(input)).isEmpty();
    }

    @Test
    void masksKeepJustEnoughToRecognise() {
        assertThat(PhoneNumbers.mask("254712345678")).isEqualTo("0712 ••• 678");
        assertThat(PhoneNumbers.mask("256772123456")).isEqualTo("+256 ••• 456");
        assertThat(PhoneNumbers.maskName("Bob Kamau")).isEqualTo("Bob K.");
        assertThat(PhoneNumbers.maskName("  Wanjiru   Njeri Mwangi ")).isEqualTo("Wanjiru M.");
        assertThat(PhoneNumbers.maskName("Otieno")).isEqualTo("Otieno");
    }
}
