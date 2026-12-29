package com.samwan.kibetipay.transfer.internal.command;

import static com.samwan.kibetipay.shared.time.TimeConfig.BUSINESS_ZONE;

import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.transfer.TransferEvents.TransferRejected;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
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
        return exceeded(sender, amount, clock.instant());
    }

    record Decision(Instant at, Optional<String> rejection) {}

    @Transactional(propagation = Propagation.MANDATORY)
    Decision checkSettlement(Transfer transfer) {
        if (!applies(transfer.initiatorId(), transfer.recipientId())) {
            return new Decision(clock.instant(), Optional.empty());
        }
        var amount = transfer.amount();
        // Separate statements: after waiting, READ COMMITTED must see the previous sender's commit.
        jdbc.sql("SELECT pg_advisory_xact_lock(:ns, hashtext(:key))")
                .param("ns", LIMIT_LOCK_NAMESPACE)
                .param("key", transfer.initiatorId() + ":" + amount.currencyCode())
                .query((rs, n) -> Boolean.TRUE).single();
        // Match PostgreSQL timestamp precision even immediately before a period boundary.
        Instant at = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return new Decision(at, exceeded(transfer.initiatorId(), amount, at));
    }

    private boolean applies(String sender, String recipient) {
        return (properties.dailyLimitMinor() != null || properties.monthlyLimitMinor() != null)
                && !sender.startsWith("system:") && !recipient.startsWith("system:");
    }

    private Optional<String> exceeded(String sender, Money amount, Instant at) {
        LocalDate today = LocalDate.ofInstant(at, BUSINESS_ZONE);
        LocalDate month = today.withDayOfMonth(1);
        // COMPLETED is terminal, so updated_at is the settlement time, including for pre-limit sends.
        // PostgreSQL sums BIGINT as NUMERIC; never narrow gross turnover to a Java long.
        return jdbc.sql("""
                SELECT COALESCE(SUM(amount_minor) FILTER (WHERE updated_at >= :day AND updated_at < :tomorrow), 0)
                           AS daily_used,
                       COALESCE(SUM(amount_minor), 0) AS monthly_used
                FROM transfer
                WHERE initiator_id = :sender AND currency = :currency AND status = 'COMPLETED'
                  AND recipient_id NOT LIKE 'system:%'
                  AND updated_at >= :month AND updated_at < :nextMonth
                """)
                .param("sender", sender).param("currency", amount.currencyCode())
                .param("day", start(today)).param("tomorrow", start(today.plusDays(1)))
                .param("month", start(month)).param("nextMonth", start(month.plusMonths(1)))
                .query((rs, n) -> {
                    if (over(properties.dailyLimitMinor(), rs.getBigDecimal("daily_used"), amount)) {
                        return Optional.of(TransferRejected.DAILY_LIMIT);
                    }
                    if (over(properties.monthlyLimitMinor(), rs.getBigDecimal("monthly_used"), amount)) {
                        return Optional.of(TransferRejected.MONTHLY_LIMIT);
                    }
                    return Optional.<String>empty();
                }).single();
    }

    private static boolean over(Long limit, BigDecimal used, Money amount) {
        return limit != null && used.compareTo(BigDecimal.valueOf(limit - amount.minor())) > 0;
    }

    private static Timestamp start(LocalDate date) {
        return Timestamp.from(date.atStartOfDay(BUSINESS_ZONE).toInstant());
    }
}
