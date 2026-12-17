package com.samwan.kibetipay.mobilemoney.internal;

import com.samwan.kibetipay.shared.error.DomainException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A late settlement and a suspense posting must never both book the same inbound money. */
final class ProviderReceipts {
    private static final int RECEIPT_LOCK_NAMESPACE = 0x4D4D;

    private ProviderReceipts() {}

    static void requireUnused(JdbcClient jdbc, String provider, String receipt) {
        // A statement line might not exist yet. Lock the receipt, then read a fresh READ COMMITTED snapshot.
        jdbc.sql("SELECT pg_advisory_xact_lock(:ns, hashtext(:ref))")
                .param("ns", RECEIPT_LOCK_NAMESPACE).param("ref", provider + ":" + receipt)
                .query((rs, n) -> Boolean.TRUE).single();
        boolean booked = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM mobilemoney_collection
                    WHERE provider = :provider AND provider_receipt = :receipt AND status = 'COMPLETED'
                    UNION ALL
                    SELECT 1 FROM mobilemoney_provider_transaction p
                    JOIN mobilemoney_suspense_item s ON s.provider_transaction_id = p.id
                    WHERE p.provider = :provider AND p.provider_reference = :receipt
                )
                """).param("provider", provider).param("receipt", receipt).query(Boolean.class).single();
        if (booked) {
            throw new DomainException.Conflict("already_credited", "This provider receipt has already been booked");
        }
    }
}
