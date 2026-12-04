package com.samwan.kibetipay.customer.internal;

import java.util.Optional;

/**
 * Phone numbers as people type them, turned into international digits without '+'. Local numbers
 * get the Kenyan country code, the platform's home market: 0712 345 678, 712345678, +254712345678
 * and 254712345678 are the same number.
 */
final class PhoneNumbers {

    static final String COUNTRY_CODE = "254";

    private PhoneNumbers() {
    }

    /** Empty when the input isn't a phone number (for example, a username). */
    static Optional<String> normalize(String input) {
        if (input == null) {
            return Optional.empty();
        }
        String s = input.replaceAll("[\\s\\-().]", "");
        if (s.startsWith("+")) {
            s = s.substring(1);
        } else if (s.startsWith("00")) {
            s = s.substring(2);
        }
        if (!s.matches("[0-9]{9,15}")) {
            return Optional.empty();
        }
        if (s.matches("0[17][0-9]{8}")) {
            return Optional.of(COUNTRY_CODE + s.substring(1));
        }
        if (s.matches("[17][0-9]{8}")) {
            return Optional.of(COUNTRY_CODE + s);
        }
        return s.matches("[1-9][0-9]{7,14}") ? Optional.of(s) : Optional.empty();
    }

    /** 254712345678 -> 0712 ••• 678: enough to recognise a number, not to collect it. */
    static String mask(String phone) {
        if (phone == null || phone.length() < 8) {
            return phone;
        }
        String local = phone.startsWith(COUNTRY_CODE) ? "0" + phone.substring(COUNTRY_CODE.length()) : "+" + phone;
        return local.substring(0, 4) + " ••• " + local.substring(local.length() - 3);
    }

    /** "Bob Kamau Otieno" -> "Bob O.": what M-Pesa-style confirmations show before you pay. */
    static String maskName(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        String[] parts = fullName.trim().split("\\s+");
        return parts.length == 1 ? parts[0] : parts[0] + " " + parts[parts.length - 1].charAt(0) + ".";
    }
}
