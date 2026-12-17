package com.samwan.kibetipay.mobilemoney.internal;

import com.samwan.kibetipay.mobilemoney.MobileMoneyGateway;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Offline stand-in for M-Pesa, for dev, tests and demos without Daraja credentials.
 *
 * <ul>
 *   <li>Deterministic: the same idempotency key always yields the same provider id, which is how
 *       a real provider behaves on a retried request, so idempotency bugs show up locally.</li>
 *   <li>Test numbers: any MSISDN ending in 0000 is REJECTED (simulates "insufficient balance" /
 *       "request cancelled by user"), so failure paths can be exercised on purpose.</li>
 * </ul>
 */
class SimulatedMobileMoneyGateway implements MobileMoneyGateway {

    static final String PROVIDER = "simulator";
    private static final Logger log = LoggerFactory.getLogger(SimulatedMobileMoneyGateway.class);
    private final JdbcClient jdbc;
    private final boolean simulateTimeouts;

    SimulatedMobileMoneyGateway(JdbcClient jdbc, boolean simulateTimeouts) {
        this.jdbc = jdbc;
        this.simulateTimeouts = simulateTimeouts;
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public Requested requestCollection(CollectionRequest r) {
        log.info("[simulator] STK push {} to {} for {} ref={}", r.idempotencyKey(), mask(r.msisdn()), r.amount(),
                r.accountReference());
        var response = respond("ws_CO_", r.idempotencyKey(), r.msisdn());
        var outcome = response.status() == Status.REJECTED ? CollectionOutcome.REJECTED : CollectionOutcome.PENDING;
        // These exact fixtures lose the acknowledgement or the final callback, never both on a normal request.
        boolean timeout = false;
        if (simulateTimeouts) {
            switch (r.msisdn()) {
                case "254700000001" -> {
                    outcome = CollectionOutcome.SUCCEEDED;
                    timeout = true;
                }
                case "254700000002" -> {
                    outcome = CollectionOutcome.FAILED;
                    timeout = true;
                }
                case "254700000003" -> timeout = true;
                case "254700000004" -> outcome = CollectionOutcome.SUCCEEDED;
            }
        }
        String receipt = outcome == CollectionOutcome.SUCCEEDED ? "sim-" + response.providerRequestId() : null;
        jdbc.sql("""
                INSERT INTO mobilemoney_simulated_collection (request_key, amount_minor, currency, outcome, receipt)
                VALUES (:key, :amount, :currency, :outcome, :receipt) ON CONFLICT (request_key) DO NOTHING
                """).param("key", r.idempotencyKey()).param("amount", r.amount().minor())
                .param("currency", r.amount().currencyCode()).param("outcome", outcome.name())
                .param("receipt", receipt).update();
        if (timeout) {
            throw new DomainException.Unavailable("simulated_timeout", "Simulated acknowledgement lost", null);
        }
        return response;
    }

    @Override
    public Optional<CollectionReport> collectionStatus(String idempotencyKey) {
        return jdbc.sql("""
                SELECT request_key, amount_minor, currency, outcome, receipt
                FROM mobilemoney_simulated_collection WHERE request_key = :key
                """).param("key", idempotencyKey)
                .query((rs, n) -> new CollectionReport(provider(), rs.getString("request_key"),
                        requestId("ws_CO_", idempotencyKey),
                        Money.of(rs.getLong("amount_minor"), rs.getString("currency")),
                        CollectionOutcome.valueOf(rs.getString("outcome")), rs.getString("receipt")))
                .optional();
    }

    @Override
    public Requested requestPayout(PayoutRequest r) {
        log.info("[simulator] B2C payout {} to {} for {}", r.idempotencyKey(), mask(r.msisdn()), r.amount());
        return respond("AG_", r.idempotencyKey(), r.msisdn());
    }

    private Requested respond(String prefix, String key, String msisdn) {
        String id = requestId(prefix, key);
        if (msisdn.endsWith("0000")) {
            return new Requested(provider(), id, Status.REJECTED, "Simulated rejection for test number");
        }
        return new Requested(provider(), id, Status.ACCEPTED, "Accepted by simulator");
    }

    private static String requestId(String prefix, String key) {
        return prefix + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    /** Phone numbers are personal data: never log them in full. */
    static String mask(String msisdn) {
        return msisdn.substring(0, 2) + "***" + msisdn.substring(msisdn.length() - 3);
    }
}
