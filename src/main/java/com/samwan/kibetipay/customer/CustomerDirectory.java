package com.samwan.kibetipay.customer;

import java.util.Optional;

/**
 * Who a user is: full name and phone number. The username remains the account key everywhere else;
 * this is what people recognise, and what a lookup confirms before money or a loan offer moves.
 */
public interface CustomerDirectory {

    Optional<Profile> profile(String userId);

    /** Creates or replaces the profile. The phone may be in local (0712…) or international form. */
    Profile save(String userId, String fullName, String phone);

    /** {@code phone}: international digits without '+', e.g. 254712345678. */
    record Profile(String userId, String fullName, String phone) {}
}
