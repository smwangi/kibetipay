package com.samwan.kibetipay.search.internal;

import static com.samwan.kibetipay.search.internal.DocumentWriter.fields;

import com.samwan.kibetipay.lending.LendingEvents.LoanDeclined;
import com.samwan.kibetipay.lending.LendingEvents.LoanDefaulted;
import com.samwan.kibetipay.lending.LendingEvents.LoanDisbursed;
import com.samwan.kibetipay.lending.LendingEvents.LoanRepaid;
import com.samwan.kibetipay.lending.LendingEvents.RepaymentReceived;
import com.samwan.kibetipay.search.internal.SearchIndices.Kind;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.opensearch.client.json.JsonData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Component;

/**
 * Projects lending events into the {@code loans} index: one document per loan, enriched as events arrive.
 * Loans enter the index when disbursed or declined ({@code LoanApplied} only carries an id).
 */
@Component
@ConditionalOnBooleanProperty("app.search.enabled")
class LoanIndexer {

    private enum Status {
        ACTIVE,
        DEFAULTED,
        REPAID,
        DECLINED
    }

    static final Map<String, Integer> RANKS = Map.of(Status.ACTIVE.name(), 1, Status.DEFAULTED.name(), 2, Status.REPAID.name(), 3, Status.DECLINED.name(), 3);

    /**
     * A running total is NOT naturally idempotent: a redelivered repayment would be counted twice.
     * So the document remembers which repayment ids it has applied and turns a repeat into a no-op.
     */
    static final String REPAYMENT_SCRIPT = """
            if (ctx._source.repaymentIds == null) {
              ctx._source.repaymentIds = [];
            }
            if (ctx._source.repaymentIds.contains(params.repaymentId)) {
              ctx.op = 'none';
            } else {
              ctx._source.repaymentIds.add(params.repaymentId);
              ctx._source.loanId = params.loanId;
              ctx._source.borrowerId = params.borrowerId;
              if (ctx._source.currency == null) {
                ctx._source.currency = params.currency;
              }
              ctx._source.repaidMinor = (ctx._source.repaidMinor == null ? 0 : ctx._source.repaidMinor) + params.amountMinor;
              ctx._source.repaymentCount = (ctx._source.repaymentCount == null ? 0 : ctx._source.repaymentCount) + 1;
              if (ctx._source.lastRepaymentAt == null || params.at > ctx._source.lastRepaymentAt) {
                ctx._source.lastRepaymentAt = params.at;
              }
              if (ctx._source.updatedAt == null || params.at > ctx._source.updatedAt) {
                ctx._source.updatedAt = params.at;
              }
            }
            """;

    private static final Logger log = LoggerFactory.getLogger(LoanIndexer.class);

    private final DocumentWriter writer;

    LoanIndexer(DocumentWriter writer) {
        this.writer = writer;
    }

    @ApplicationModuleListener
    @Retryable(maxRetries = 3, delay = 200, multiplier = 3)
    void on(LoanDisbursed e) {
        warnIfCurrencyReplaced(e.loanId(), "LoanDisbursed", e.currency());
        writer.upsertWithStatus(Kind.LOANS, e.loanId().toString(), fields(
                "loanId", e.loanId().toString(),
                "borrowerId", e.borrowerId(),
                "agentId", str(e.agentId()),
                "principalMinor", e.principalMinor(),
                "currency", e.currency(),
                "disbursedAt", e.at().toEpochMilli()), Status.ACTIVE.name(), RANKS, e.at());
    }

    @ApplicationModuleListener
    @Retryable(maxRetries = 3, delay = 200, multiplier = 3)
    void on(LoanDeclined e) {
        writer.upsertWithStatus(Kind.LOANS, e.loanId().toString(), fields(
                "loanId", e.loanId().toString(),
                "borrowerId", e.borrowerId(),
                "declineReasons", e.reasons()), Status.DECLINED.name(), RANKS, e.at());
    }

    @ApplicationModuleListener
    @Retryable(maxRetries = 3, delay = 200, multiplier = 3)
    void on(RepaymentReceived e) {
        var upserted = writer.scriptedUpsert(Kind.LOANS, e.loanId().toString(), REPAYMENT_SCRIPT, Map.of(
                "loanId", JsonData.of(e.loanId().toString()),
                "repaymentId", JsonData.of(e.repaymentId().toString()),
                "borrowerId", JsonData.of(e.borrowerId()),
                "amountMinor", JsonData.of(e.amountMinor()),
                "currency", JsonData.of(e.currency()),
                "at", JsonData.of(e.at().toEpochMilli())), List.of("currency"));
        // The script keeps the currency already on the loan. Only warn when this delivery changed the
        // document: a redelivered repayment is a no-op and was already reported the first time.
        if (upserted.changed()) {
            warnOnCurrencyMismatch(e.loanId(), "RepaymentReceived", upserted.fields().get("currency"), e.currency());
        }
    }

    @ApplicationModuleListener
    @Retryable(maxRetries = 3, delay = 200, multiplier = 3)
    void on(LoanRepaid e) {
        writer.upsertWithStatus(Kind.LOANS, e.loanId().toString(), fields(
                "loanId", e.loanId().toString(),
                "borrowerId", e.borrowerId(),
                "agentId", str(e.agentId())), Status.REPAID.name(), RANKS, e.at());
    }

    @ApplicationModuleListener
    @Retryable(maxRetries = 3, delay = 200, multiplier = 3)
    void on(LoanDefaulted e) {
        warnIfCurrencyReplaced(e.loanId(), "LoanDefaulted", e.currency());
        writer.upsertWithStatus(Kind.LOANS, e.loanId().toString(), fields(
                "loanId", e.loanId().toString(),
                "borrowerId", e.borrowerId(),
                "agentId", str(e.agentId()),
                "outstandingMinor", e.outstandingMinor(),
                "currency", e.currency()), Status.DEFAULTED.name(), RANKS, e.at());
    }

    /**
     * Disbursement and default events come from the loan itself, so their currency wins and overwrites
     * whatever a repayment indexed first. Warn when that replaces a different currency: lending checks
     * repayments against the loan's currency, so a difference means a lending bug, not a search problem.
     *
     * <p>Best effort: the read and the following write are not atomic, so a repayment for the same loan
     * indexed in between could go unreported. That only costs a warning; the stored currency is right.
     */
    private void warnIfCurrencyReplaced(UUID loanId, String eventType, String eventCurrency) {
        Object stored = writer.fetch(Kind.LOANS, loanId.toString(), List.of("currency")).get("currency");
        warnOnCurrencyMismatch(loanId, eventType, stored, eventCurrency);
    }

    private static void warnOnCurrencyMismatch(UUID loanId, String eventType, Object storedCurrency,
                                               String eventCurrency) {
        if (storedCurrency == null || eventCurrency.equals(storedCurrency)) {
            return;
        }
        log.atWarn()
                .addKeyValue("event", "search.loan.currency_mismatch")
                .addKeyValue("loanId", loanId)
                .addKeyValue("eventType", eventType)
                .addKeyValue("storedCurrency", storedCurrency)
                .addKeyValue("eventCurrency", eventCurrency)
                .log("{} currency {} differs from indexed loan currency {} for loan {}",
                        eventType, eventCurrency, storedCurrency, loanId);
    }

    private static String str(UUID id) {
        return Objects.toString(id, null);
    }
}
