package com.samwan.kibetipay.transfer.internal.command;

import static com.samwan.kibetipay.shared.time.TimeConfig.BUSINESS_ZONE;

import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.transfer.TransferEvents.TransferRejected;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
class TransferLimits {
    private static final int LIMIT_LOCK_NAMESPACE = 0x544C;

    private final JdbcClient jdbc;
    private final TransferProperties properties;
    private final Clock clock;

    TransferLimits(JdbcClient jdbc, TransferProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    Optional<String> checkRequest(String sender, String recipient, Money amount) {
        if (!applies(sender, recipient)) {
            return Optional.empty();
        }
        return exceeded(sender, amount);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Optional<String> checkSettlement(Transfer transfer) {
        if (!applies(transfer.initiatorId(), transfer.recipientId())) {
            return Optional.empty();
        }
        var amount = transfer.amount();
        // Separate statements: after waiting, READ COMMITTED must see the previous sender's commit.
        jdbc.sql("SELECT pg_advisory_xact_lock(:ns, hashtext(:key))")
                .param("ns", LIMIT_LOCK_NAMESPACE)
                .param("key", transfer.initiatorId() + ":" + amount.currencyCode())
                .query((rs, n) -> Boolean.TRUE).single();
        return exceeded(transfer.initiatorId(), amount);
    }

    private boolean applies(String sender, String recipient) {
        return properties.dailyLimitMinor() != null && properties.monthlyLimitMinor() != null
                && !sender.startsWith("system:") && !recipient.startsWith("system:");
    }

    private Optional<String> exceeded(String sender, Money amount) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE);
        LocalDate month = today.withDayOfMonth(1);
        // COMPLETED is terminal, so updated_at is the settlement time, including for pre-limit sends.
        // PostgreSQL sums BIGINT as NUMERIC; never narrow gross turnover to a Java long.
        return jdbc.sql("""
                SELECT COALESCE(SUM(amount_minor) FILTER (WHERE updated_at >= :day AND updated_at < :tomorrow), 0)
                           > :dailyRemaining AS daily_exceeded,
                       COALESCE(SUM(amount_minor), 0) > :monthlyRemaining AS monthly_exceeded
                FROM transfer
                WHERE initiator_id = :sender AND currency = :currency AND status = 'COMPLETED'
                  AND recipient_id NOT LIKE 'system:%'
                  AND updated_at >= :month AND updated_at < :nextMonth
                """)
                .param("sender", sender).param("currency", amount.currencyCode())
                .param("day", start(today)).param("tomorrow", start(today.plusDays(1)))
                .param("month", start(month)).param("nextMonth", start(month.plusMonths(1)))
                .param("dailyRemaining", properties.dailyLimitMinor() - amount.minor())
                .param("monthlyRemaining", properties.monthlyLimitMinor() - amount.minor())
                .query((rs, n) -> {
                    if (rs.getBoolean("daily_exceeded")) {
                        return Optional.of(TransferRejected.DAILY_LIMIT);
                    }
                    if (rs.getBoolean("monthly_exceeded")) {
                        return Optional.of(TransferRejected.MONTHLY_LIMIT);
                    }
                    return Optional.<String>empty();
                }).single();
    }

    private static Timestamp start(LocalDate date) {
        return Timestamp.from(date.atStartOfDay(BUSINESS_ZONE).toInstant());
    }
}
