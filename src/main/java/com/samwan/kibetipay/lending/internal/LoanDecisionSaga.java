package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.lending.LendingJournalKinds;
import com.samwan.kibetipay.agent.AgentApi;
import com.samwan.kibetipay.lending.LendingEvents.LoanApplied;
import com.samwan.kibetipay.lending.LendingEvents.LoanDeclined;
import com.samwan.kibetipay.lending.LendingEvents.LoanDisbursed;
import com.samwan.kibetipay.lending.internal.LendingTelemetry.DeclineReason;
import com.samwan.kibetipay.lending.internal.LendingTelemetry.ReviewReason;
import com.samwan.kibetipay.risk.RiskApi;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.wallet.WalletApi;
import com.samwan.kibetipay.wallet.WalletApi.JournalRequest;
import com.samwan.kibetipay.wallet.WalletApi.Leg;
import com.samwan.kibetipay.wallet.WalletApi.SystemAccounts;
import io.micrometer.observation.annotation.Observed;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Loan approval saga: credit score ─▶ agent limit ─▶ fraud check ─▶ disburse.
 * Same crash-safety recipe as transfers: every step is idempotent and its own transaction,
 * the ledger posting is keyed by "loan:disburse:{id}", and scheduled outbox recovery retries failed deliveries.
 */
@Component
class LoanDecisionSaga {

    private final LoanRepository loans;
    private final ProductCatalog products;
    private final CreditModel creditModel;
    private final AgentApi agents;
    private final RiskApi risk;
    private final WalletApi wallets;
    private final BorrowingLimits limits;
    private final LendingProperties props;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final LendingTelemetry telemetry;

    LoanDecisionSaga(LoanRepository loans, ProductCatalog products, CreditModel creditModel, AgentApi agents,
                     RiskApi risk, WalletApi wallets, BorrowingLimits limits, LendingProperties props,
                     ApplicationEventPublisher events, TransactionTemplate tx, Clock clock, LendingTelemetry telemetry) {
        this.loans = loans;
        this.products = products;
        this.creditModel = creditModel;
        this.agents = agents;
        this.risk = risk;
        this.wallets = wallets;
        this.limits = limits;
        this.props = props;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
        this.telemetry = telemetry;
    }

    @Async
    @TransactionalEventListener
    @Observed(name = "lending.decide")
    void on(LoanApplied event) {
        decide(event.loanId());
    }

    void decide(UUID loanId) {
        var loan = loans.findById(loanId).orElseThrow();
        if (loan.status() != Loan.Status.APPLIED) {
            return;   // already decided: replayed event
        }
        var product = products.require(loan.productCode());

        // 1. Credit score (borrower's ability and willingness to repay).
        var score = creditModel.score(loan.borrowerId(), product, loan.principal().minor());
        String reasons = creditModel.name() + ": " + String.join(", ", score.reasons());
        tx.executeWithoutResult(s -> loans.findById(loanId).orElseThrow().scored(score.value(), reasons));
        if (score.hardDecline() || score.value() < props.reviewScore()) {
            decline(loanId, DeclineReason.CREDIT, "credit: " + reasons);
            return;
        }

        // 2. Early refusal only. Capacity is not reserved while scoring or awaiting review.
        var agent = agents.get(loan.agentId());
        if (loan.principal().compareTo(limits.agentHeadroom(agent)) > 0) {
            decline(loanId, DeclineReason.AGENT_LIMIT, "agent_limit_exceeded");
            return;
        }

        // 3. Fraud signals reuse the risk module: the subject is the AGENT (pushy agents, ghost
        //    borrowers, origination velocity), the balance is the pool (draining it is suspicious).
        var pool = wallets.get(SystemAccounts.LENDING_POOL, loan.currency()).balance();
        var fraud = risk.assess(new RiskApi.RiskRequest(loanId, agent.userId(), loan.borrowerId(),
                loan.principal(), pool, loan.appliedAt()));
        switch (fraud.outcome()) {
            case REJECT -> {
                decline(loanId, DeclineReason.FRAUD, "fraud: " + String.join(", ", fraud.reasons()));
                return;
            }
            case REVIEW -> {
                holdForReview(loanId, ReviewReason.FRAUD_SIGNALS);
                return;
            }
            case APPROVE -> { }
        }

        // 4. Borderline credit goes to a human; strong credit is auto-disbursed.
        if (score.value() < props.approveScore()) {
            holdForReview(loanId, ReviewReason.BORDERLINE_CREDIT);
        } else {
            disburse(loanId);
        }
    }

    /** Also called from the admin review queue. */
    void disburse(UUID loanId) {
        try {
            tx.executeWithoutResult(s -> {
                var l = loans.findForUpdate(loanId).orElseThrow();
                if (l.status() == Loan.Status.ACTIVE) {
                    return;   // replay: already disbursed, nothing to report
                }
                if (l.status() != Loan.Status.APPLIED && l.status() != Loan.Status.IN_REVIEW) {
                    throw new DomainException.Conflict("invalid_loan_state", "Loan " + loanId + " is " + l.status());
                }
                // Separate statements: after waiting for another loan's commit, READ COMMITTED
                // gives the exposure query a fresh snapshot of that agent's installments.
                var agent = agents.getForUpdate(l.agentId());
                if (l.principal().compareTo(limits.agentHeadroom(agent)) > 0) {
                    decline(l, DeclineReason.AGENT_LIMIT, "agent_limit_exceeded");
                    return;
                }
                var receipt = wallets.postJournal(new JournalRequest("loan:disburse:" + loanId,
                        LendingJournalKinds.LOAN_DISBURSEMENT, List.of(
                        Leg.debit(SystemAccounts.LENDING_POOL, l.principal()),
                        Leg.credit(l.borrowerId(), l.principal()))));
                l.activate(receipt.journalId(), LocalDate.now(clock));
                events.publishEvent(new LoanDisbursed(l.id(), l.borrowerId(), l.agentId(), l.principal().minor(),
                        l.currency(), Instant.now(clock)));
                telemetry.disbursed(l, receipt.journalId());   // reported after commit
            });
        } catch (WalletApi.InsufficientFundsException poolEmpty) {
            decline(loanId, DeclineReason.POOL_EXHAUSTED, "lending_pool_exhausted");
        }
    }

    void decline(UUID loanId, DeclineReason reason, String reasons) {
        tx.executeWithoutResult(s -> {
            var l = loans.findForUpdate(loanId).orElseThrow();
            if (l.status() == Loan.Status.DECLINED) {
                return;   // replay
            }
            decline(l, reason, reasons);
        });
    }

    private void decline(Loan loan, DeclineReason reason, String reasons) {
        loan.decline(reasons);
        events.publishEvent(new LoanDeclined(loan.id(), loan.borrowerId(), reasons, Instant.now(clock)));
        telemetry.declined(loan.id(), reason);
    }

    private void holdForReview(UUID loanId, ReviewReason reason) {
        tx.executeWithoutResult(s -> {
            loans.findById(loanId).orElseThrow().holdForReview();
            telemetry.heldForReview(loanId, reason);
        });
    }

    void requireInReview(UUID loanId) {
        var l = loans.findById(loanId)
                .orElseThrow(() -> new DomainException.NotFound("loan_not_found", "No loan " + loanId));
        if (l.status() != Loan.Status.IN_REVIEW) {
            throw new DomainException.Conflict("not_in_review", "Loan is " + l.status());
        }
    }

}
