package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.samwan.kibetipay.agent.AgentApi.AgentView;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.wallet.WalletApi;
import com.samwan.kibetipay.wallet.WalletApi.SystemAccounts;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AgentExposureIntegrationTest extends LoanDisbursementTestSupport {

    private AgentView agent;

    @BeforeEach
    void setUp() {
        agent = registerAgent(PRINCIPAL);
        pool.fund(Money.of(20_000_00, "KES"), agent.id().toString());
    }

    @Test
    void automaticAndReviewedLoansCompeteForTheSameCapacity() throws Exception {
        var automatic = accepted(agent, false);
        var reviewed = accepted(agent, true);
        var before = balance(SystemAccounts.LENDING_POOL);

        var results = Race.run(2, 2, i -> () -> {
            if (i == 0) {
                saga.disburse(automatic.id());
            } else {
                admin.approve(reviewed.id());
            }
            return null;
        });

        assertThat(Race.failures(results)).isEmpty();
        assertThat(List.of(checkedOutcome(automatic, "agent_limit_exceeded"),
                checkedOutcome(reviewed, "agent_limit_exceeded")))
                .containsExactlyInAnyOrder(Loan.Status.ACTIVE, Loan.Status.DECLINED);
        assertThat(limits.agentExposure(agent.id())).isEqualTo(PRINCIPAL.minor());
        assertThat(balance(SystemAccounts.LENDING_POOL)).isEqualTo(before.minus(PRINCIPAL));
    }

    @Test
    void approvalRechecksCapacityAfterAnotherLoanSettles() {
        var waiting = accepted(agent, true);
        var first = accepted(agent, false);
        saga.decide(first.id());
        saga.disburse(first.id());
        admin.approve(waiting.id());

        assertThat(checkedOutcome(first, "agent_limit_exceeded")).isEqualTo(Loan.Status.ACTIVE);
        assertThat(checkedOutcome(waiting, "agent_limit_exceeded")).isEqualTo(Loan.Status.DECLINED);
    }

    @Test
    void lockingOneAgentDoesNotBlockAnotherAgentsDisbursement() {
        var other = accepted(registerAgent(PRINCIPAL), false);
        tx.executeWithoutResult(status -> {
            agents.getForUpdate(agent.id());
            CompletableFuture.runAsync(() -> saga.disburse(other.id())).orTimeout(10, TimeUnit.SECONDS).join();
        });
        assertThat(balance(other.borrowerId())).isEqualTo(PRINCIPAL);
    }

    @Test
    void rollbackAndPrincipalRepaymentReleaseCapacity() {
        var first = accepted(agent, false);
        tx.executeWithoutResult(status -> {
            saga.disburse(first.id());
            status.setRollbackOnly();
        });
        assertThat(limits.agentExposure(agent.id())).isZero();
        assertThat(balance(first.borrowerId())).isEqualTo(Money.zero("KES"));
        saga.disburse(first.id());
        var total = fundRepayment(first);
        repayments.repay(first.id(), first.borrowerId(), RepaymentService.Channel.WALLET, total, "repay:" + first.id());
        assertThat(limits.agentExposure(agent.id())).isZero();

        var next = accepted(agent, true);
        admin.approve(next.id());
        assertThat(balance(next.borrowerId())).isEqualTo(PRINCIPAL);
        assertThat(limits.agentExposure(agent.id())).isEqualTo(PRINCIPAL.minor());
    }
}
