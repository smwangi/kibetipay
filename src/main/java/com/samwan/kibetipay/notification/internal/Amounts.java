package com.samwan.kibetipay.notification.internal;

import com.samwan.kibetipay.shared.money.Money;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/** Amounts as customers read them in messages: "KES 3,000.00". */
final class Amounts {

    private Amounts() {
    }

    static String display(Money money) {
        BigDecimal major = money.toMajor();
        int digits = Math.max(major.scale(), 0);
        var format = new DecimalFormat("#,##0" + (digits > 0 ? "." + "0".repeat(digits) : ""),
                DecimalFormatSymbols.getInstance(Locale.ROOT));
        return money.currencyCode() + " " + format.format(major);
    }

    /** {@code major} is an API decimal string such as "3000.00"; {@code null} if it can't be read. */
    static String display(String major, String currency) {
        if (major == null || currency == null) {
            return null;
        }
        try {
            return display(Money.ofMajor(new BigDecimal(major), currency));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
