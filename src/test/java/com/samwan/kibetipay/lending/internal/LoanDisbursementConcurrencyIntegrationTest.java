package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.wallet.WalletApi.SystemAccounts;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

class LoanDisbursementConcurrencyIntegrationTest extends LoanDisbursementTestSupport {

    @Test
    void concurrentRetriesDisburseTheSameLoanOnce() throws Exception {
        var agent = registerAgent(PRINCIPAL);
        var loan = accepted(agent, false);
        var before = fundPool(8);

        raceDisbursements(Collections.nCopies(8, loan));

        assertThat(checkedOutcome(loan, "agent_limit_exceeded")).isEqualTo(Loan.Status.ACTIVE);
        assertThat(limits.agentExposure(agent.id())).isEqualTo(PRINCIPAL.minor());
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(before.minus(PRINCIPAL));
    }

    @RepeatedTest(10)
    void concurrentApprovalAndDeclineHaveOneWinnerAndOnlyApprovalPosts() throws Exception {
        var agent = registerAgent(PRINCIPAL);
        var loan = accepted(agent, true);
        var before = fundPool(1);

        var results = Race.run(2, 2, i -> () -> {
            if (i == 0) {
                admin.approve(loan.id());
                return Loan.Status.ACTIVE;
            }
            admin.decline(loan.id(), new LendingAdminController.DeclineRequest("review decision"));
            return Loan.Status.DECLINED;
        });

        assertThat(Race.failures(results)).singleElement().isInstanceOfSatisfying(DomainException.Conflict.class,
                conflict -> assertThat(conflict.code()).isIn("not_in_review", "invalid_loan_state"));
        var outcome = checkedOutcome(loan, "analyst: review decision");
        assertThat(Race.successes(results, Loan.Status.class)).containsExactly(outcome);
        boolean approved = outcome == Loan.Status.ACTIVE;
        assertThat(limits.agentExposure(agent.id())).isEqualTo(approved ? PRINCIPAL.minor() : 0);
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(approved ? before.minus(PRINCIPAL) : before);
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void differentAgentsCannotOverdrawTheLastPoolPrincipal() throws Exception {
        // Start with a fresh Postgres pool, not the accumulated funding from other tests.
        assertThat(fundPool(1)).isEqualTo(PRINCIPAL);
        var applicants = IntStream.range(0, 8).mapToObj(i -> accepted(registerAgent(PRINCIPAL), false)).toList();

        raceDisbursements(applicants);

        int active = 0;
        for (var loan : applicants) {
            boolean paid = checkedOutcome(loan, "lending_pool_exhausted") == Loan.Status.ACTIVE;
            if (paid) {
                active++;
            }
            assertThat(limits.agentExposure(loan.agentId())).isEqualTo(paid ? PRINCIPAL.minor() : 0);
        }
        assertThat(active).isOne();
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(Money.zero("KES"));
    }

    @Test
    void concurrentDisbursementCannotSpendUncommittedPrincipalRepayment() {
        var agent = registerAgent(PRINCIPAL);
        var first = accepted(agent, false);
        var competing = accepted(agent, true);
        var before = fundPool(2);
        saga.disburse(first.id());
        var total = fundRepayment(first);

        tx.executeWithoutResult(status -> {
            repayments.repay(first.id(), first.borrowerId(), RepaymentService.Channel.WALLET, total, "repay:" + first.id());
            loans.flush();
            // The repaying transaction sees the released capacity, but the analyst must not.
            assertThat(limits.agentExposure(agent.id())).isZero();
            CompletableFuture.runAsync(() -> admin.approve(competing.id())).orTimeout(10, TimeUnit.SECONDS).join();
        });

        assertThat(checkedOutcome(competing, "agent_limit_exceeded")).isEqualTo(Loan.Status.DECLINED);
        assertThat(loans.findById(first.id()).orElseThrow().status()).isEqualTo(Loan.Status.REPAID);
        assertThat(balance(first.borrowerId())).isEqualTo(Money.zero("KES"));
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(before);
        var next = accepted(agent, false);
        saga.disburse(next.id());
        assertThat(checkedOutcome(next, "agent_limit_exceeded")).isEqualTo(Loan.Status.ACTIVE);
        assertThat(limits.agentExposure(agent.id())).isEqualTo(PRINCIPAL.minor());
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(before.minus(PRINCIPAL));
    }

    @Test
    void sixtyFourConcurrentBorrowersUseExactlyTheAvailableAgentCapacity() throws Exception {
        int borrowers = 64;
        int capacity = 8;
        var limit = principals(capacity);
        var agent = registerAgent(limit);
        var applicants = IntStream.range(0, borrowers).mapToObj(i -> accepted(agent, false)).toList();
        var before = fundPool(borrowers);

        raceDisbursements(applicants);

        long active = applicants.stream().map(loan -> checkedOutcome(loan, "agent_limit_exceeded"))
                .filter(status -> status == Loan.Status.ACTIVE).count();
        assertThat(active).isEqualTo(capacity);
        assertThat(limits.agentExposure(agent.id())).isEqualTo(limit.minor());
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(before.minus(limit));
    }

    private void raceDisbursements(List<Loan> applicants) throws Exception {
        var results = Race.run(applicants.size(), applicants.size(), i -> () -> {
            saga.disburse(applicants.get(i).id());
            return null;
        });
        assertThat(Race.failures(results)).isEmpty();
    }

    private Money fundPool(int count) {
        pool.fund(principals(count), UUID.randomUUID().toString());
        return balance(SystemAccounts.LENDING_POOL);
    }

    private static Money principals(int count) {
        return Money.of(Math.multiplyExact(PRINCIPAL.minor(), count), PRINCIPAL.currencyCode());
    }
}
