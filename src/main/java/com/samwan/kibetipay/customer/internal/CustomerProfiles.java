package com.samwan.kibetipay.customer.internal;

import com.samwan.kibetipay.customer.CustomerDirectory;
import com.samwan.kibetipay.shared.error.DomainException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class CustomerProfiles implements CustomerDirectory {

    private final JdbcClient jdbc;
    private final Clock clock;

    CustomerProfiles(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public Optional<Profile> profile(String userId) {
        return jdbc.sql("SELECT user_id, full_name, phone FROM customer_profile WHERE user_id = :u")
                .param("u", userId).query(Profile.class).optional();
    }

    Optional<Profile> byPhone(String phone) {
        return jdbc.sql("SELECT user_id, full_name, phone FROM customer_profile WHERE phone = :p")
                .param("p", phone).query(Profile.class).optional();
    }

    @Override
    public Profile save(String userId, String fullName, String phone) {
        String name = fullName == null ? "" : fullName.trim().replaceAll("\\s+", " ");
        if (name.length() < 2 || name.length() > 100) {
            throw new DomainException.RuleViolation("invalid_name", "Enter the customer's full name (2 to 100 characters).");
        }
        String number = PhoneNumbers.normalize(phone).orElseThrow(() ->
                new DomainException.RuleViolation("invalid_phone", "Enter a phone number such as 0712 345 678."));
        Timestamp now = Timestamp.from(Instant.now(clock));
        try {
            jdbc.sql("""
                            INSERT INTO customer_profile (user_id, full_name, phone, created_at, updated_at)
                            VALUES (:u, :n, :p, :now, :now)
                            ON CONFLICT (user_id) DO UPDATE SET full_name = :n, phone = :p, updated_at = :now
                            """)
                    .param("u", userId).param("n", name).param("p", number).param("now", now).update();
        } catch (DuplicateKeyException e) {
            throw new DomainException.Conflict("phone_in_use", "That phone number belongs to another customer.");
        }
        return new Profile(userId, name, number);
    }
}
