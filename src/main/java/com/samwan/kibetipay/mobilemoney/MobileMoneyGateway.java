package com.samwan.kibetipay.mobilemoney;

import com.samwan.kibetipay.shared.money.Money;
import java.util.Objects;
import java.util.Optional;

/**
 * Port (hexagonal architecture) to a mobile-money provider. The rest of the system talks to this
 * interface only; M-Pesa Daraja, Airtel Money or a simulator are adapters behind it.
 *
 * <p>Both operations are ASYNCHRONOUS at the provider: "ACCEPTED" means the provider took the
 * request, not that money moved. Only a confirmed result from a callback or status inquiry
 * may settle a collection.
 */
public interface MobileMoneyGateway {

    /** e.g. "simulator", "mpesa-daraja". Stored with every request for audit and reconciliation. */
    String provider();

    /** Collection: prompt the customer's phone to approve a payment (M-Pesa STK push). */
    Requested requestCollection(CollectionRequest request);

    /** Read only, by our original request key. No record is inconclusive, never permission to resubmit. */
    Optional<CollectionReport> collectionStatus(String idempotencyKey);

    enum CollectionOutcome { PENDING, REJECTED, SUCCEEDED, FAILED }

    record CollectionReport(String provider, String idempotencyKey, String providerRequestId,
                            Money amount, CollectionOutcome outcome, String receipt) {}

    /** Disbursement: send money to a phone (M-Pesa B2C), e.g. a loan payout. */
    Requested requestPayout(PayoutRequest request);

    /**
     * @param idempotencyKey our id for the request; resending the same key must not charge twice
     * @param msisdn         international number as digits, without a leading plus sign
     */
    record CollectionRequest(String idempotencyKey, String msisdn, Money amount, String accountReference,
                             String description) {
        public CollectionRequest {
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Msisdn.require(msisdn);
            requirePositive(amount);
        }
    }

    record PayoutRequest(String idempotencyKey, String msisdn, Money amount, String remarks) {
        public PayoutRequest {
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Msisdn.require(msisdn);
            requirePositive(amount);
        }
    }

    /** Provider's acknowledgement. {@code providerRequestId} is what the callback will reference. */
    record Requested(String provider, String providerRequestId, Status status, String message) {}

    enum Status {
        ACCEPTED,
        REJECTED
    }

    final class Msisdn {
        public static final String INTERNATIONAL_PATTERN = "[1-9][0-9]{7,14}";

        private Msisdn() {
        }

        /** Provider adapters are responsible for any stricter country or network rules. */
        static void require(String msisdn) {
            if (msisdn == null || !msisdn.matches(INTERNATIONAL_PATTERN)) {
                throw new IllegalArgumentException("MSISDN must contain 8 to 15 international digits without a leading plus");
            }
        }
    }

    private static void requirePositive(Money amount) {
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("Amount must be positive");
        }
    }
}
