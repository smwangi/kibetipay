package com.samwan.kibetipay.lending.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.lending.LendingEvents.LoanDefaulted;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.support.Race;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.event.TransactionalEventListener;

@TestPropertySource(properties = {"app.lending.default-after-days=2", "app.lending.eod-cron=-"})
@Import(LoanDailyJobsIntegrationTest.DefaultEvents.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LoanDailyJobsIntegrationTest extends LoanDisbursementTestSupport {

    @Autowired LoanDailyJobs jobs;
    @Autowired DefaultEvents events;
    @Autowired Clock clock;
    @Autowired LoanJobRuns runs;
    @Autowired LendingProperties properties;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired MeterRegistry metrics;

    @TestConfiguration(proxyBeanMethods = false)
    static class DefaultEvents {
        private final List<LoanDefaulted> committed = new ArrayList<>();
        private int failOn;

        List<LoanDefaulted> committed() {
            return List.copyOf(committed);
        }

        void failOnSecondDefault() {
            failOn = 2;
        }

        @EventListener
        void injectFailure(LoanDefaulted event) {
            if (--failOn == 0) {
                throw new IllegalStateException("interrupted default");
            }
        }

        @TransactionalEventListener
        void record(LoanDefaulted event) {
            committed.add(event);
        }
    }

    @Test
    void retryResumesAfterLastCommittedLoanWithoutRepeatingPenaltiesOrDefaults() {
        var today = LocalDate.now(clock);
        var first = active(today.minusDays(4));
        var second = active(today.minusDays(4));
        jobs.run(today.minusDays(2));
        assertThat(events.committed()).isEmpty();
        events.failOnSecondDefault();

        assertThatThrownBy(() -> jobs.run(today)).hasMessageContaining("interrupted default");
        assertThat(events.committed()).hasSize(1);
        assertThat(List.of(penalty(first), penalty(second))).containsExactlyInAnyOrder(225L, 150L);
        var interrupted = jobs.history(null).getFirst();
        assertThat(interrupted.runDate()).isEqualTo(today.minusDays(1));
        assertThat(interrupted.status()).isEqualTo("FAILED");
        assertThat(interrupted.defaulted()).isOne();
        assertThat(interrupted.lastLoanId()).isEqualTo(events.committed().getFirst().loanId());
        assertThat(interrupted.completedAt()).isNull();
        assertThat(metrics.get("kibetipay.lending.eod.runs").tag("result", "failed").counter().count()).isEqualTo(1);

        var result = jobs.run(today.minusDays(1));
        assertThat(result.defaulted()).isEqualTo(2);
        assertThat(result.penalised()).isEqualTo(2);
        var recovered = jobs.history(null).getFirst();
        assertThat(recovered.status()).isEqualTo("COMPLETED");
        assertThat(recovered.completedAt()).isNotNull();
        assertThat(recovered.failures()).isOne();
        assertThat(recovered.lastError()).isEqualTo("IllegalStateException");
        assertThat(jobs.run(today).penalised()).isZero();
        assertThat(jobs.run(today).ran()).isFalse();
        assertThat(events.committed()).extracting(LoanDefaulted::loanId).containsExactlyInAnyOrder(first.id(), second.id());
        assertThat(events.committed()).allSatisfy(event -> {
            assertThat(event.currency()).isEqualTo("KES");
            assertThat(event.outstandingMinor()).isEqualTo(339_225);
        });
        assertThat(penalty(first)).isEqualTo(225);
        assertThat(penalty(second)).isEqualTo(225);
    }

    @Test
    void lateFailureIsRecordedWithoutReopeningACompletedDate() {
        var today = LocalDate.now(clock);
        var loan = active(today.minusDays(1));
        jobs.run(today);
        var completed = jobs.history(null).getFirst();

        // Another worker completed the date between rollback and the failed worker's report.
        runs.failed(today, new IllegalStateException("interrupted step"));

        var recorded = jobs.history(null).getFirst();
        assertThat(recorded.failures()).isOne();
        assertThat(recorded.lastFailedAt()).isNotNull();
        assertThat(recorded.lastError()).isEqualTo("IllegalStateException");
        assertThat(recorded.status()).isEqualTo("COMPLETED");
        assertThat(recorded.completedAt()).isEqualTo(completed.completedAt());
        assertThat(jobs.run(today).ran()).isFalse();
        assertThat(penalty(loan)).isEqualTo(75);
    }

    @Test
    void scheduledRecoveryResumesAbandonedRunAndSkipsLegacyClaim() throws Exception {
        var today = LocalDate.now(clock);
        var loan = active(today.minusDays(3));
        runs.start(today.minusDays(2));
        jdbc.sql("INSERT INTO lending_job_run (job_name, run_date) VALUES ('loan-eod', :day)")
                .param("day", today.minusDays(1)).update();

        worker(LocalTime.of(0, 29), "prod").nightly();
        assertThat(penalty(loan)).isEqualTo(75);
        assertThat(jobs.run(today.minusDays(1)).ran()).isFalse();
        mvc.perform(get("/api/admin/lending/jobs/eod").with(user("operator").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("LEGACY_REVIEW"))
                .andExpect(jsonPath("$[1].status").value("COMPLETED"));

        worker(LocalTime.of(0, 30), "prod").nightly();
        assertThat(penalty(loan)).isEqualTo(150);
        assertThat(jobs.history(today)).extracting(LoanJobRuns.Run::runDate)
                .containsExactly(today.minusDays(1), today.minusDays(2));
        assertThat(events.committed()).hasSize(1);
    }

    @Test
    void scheduledCheckResumesOlderManualRunEvenWhenTodayIsComplete() {
        var today = LocalDate.now(clock);
        var loan = active(today.minusDays(1));
        jobs.run(today);
        runs.start(today.minusDays(1));

        var workerMetrics = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        worker(LocalTime.NOON, "prod", workerMetrics).nightly();

        assertThat(jobs.history(today)).singleElement().satisfies(run -> {
            assertThat(run.status()).isEqualTo("COMPLETED");
            assertThat(run.penalised()).isZero();
        });
        assertThat(penalty(loan)).isEqualTo(75);
        var noon = today.atTime(LocalTime.NOON).atZone(clock.getZone()).toEpochSecond();
        assertThat(workerMetrics.get("kibetipay.lending.eod.last.catchup").gauge().value()).isEqualTo(noon);
        assertThat(workerMetrics.scrape()).contains("kibetipay_lending_eod_last_catchup_seconds ",
                "kibetipay_lending_eod_runs_total{result=\"failed\"}");
    }

    @Test
    void repaymentRacingWithPenaltyLeavesExactlyOneConsistentOutcome() throws Exception {
        var today = LocalDate.now(clock);
        var loan = active(today.minusDays(1));
        var amount = fundRepayment(loan);
        var results = Race.run(2, 2, i -> i == 0
                ? () -> jobs.run(today)
                : () -> repayments.repay(loan.id(), loan.borrowerId(), RepaymentService.Channel.WALLET,
                        amount, "racing:" + loan.id()));
        assertThat(Race.failures(results)).isEmpty();
        var receipt = Race.successes(results, RepaymentService.Receipt.class).getFirst();
        var state = loans.findById(loan.id()).orElseThrow().status();
        assertThat(balance(loan.borrowerId())).isEqualTo(Money.zero("KES"));
        if (receipt.loanClosed()) {
            assertThat(state).isEqualTo(Loan.Status.REPAID);
            assertThat(penalty(loan)).isZero();
        } else {
            assertThat(state).isEqualTo(Loan.Status.ACTIVE);
            assertThat(penalty(loan)).isEqualTo(75);
            assertThat(receipt.outstanding()).isEqualTo("0.75");
        }
    }

    @Test
    void concurrentCatchUpCompletesEachDateOnce() throws Exception {
        var today = LocalDate.now(clock);
        var loan = active(today.minusDays(2));
        var results = Race.run(8, 8, i -> () -> jobs.run(today));
        assertThat(Race.failures(results)).isEmpty();
        assertThat(Race.successes(results, LoanDailyJobs.Result.class)).filteredOn(LoanDailyJobs.Result::ran).hasSize(1);
        assertThat(penalty(loan)).isEqualTo(150);
        assertThat(events.committed()).isEmpty();
    }

    @Test
    void missedDaysUseRemainingPrincipalAndNeverReopenPaidLoans() {
        var today = LocalDate.now(clock);
        var partial = active(today.minusDays(2));
        var paid = active(today.minusDays(2));
        var capped = active(today.minusDays(2));
        var dueToday = active(today);
        // First instalment: 9,750 in fees and interest, then 25,000 of its 75,000 principal.
        repayments.repay(partial.id(), partial.borrowerId(), RepaymentService.Channel.WALLET,
                Money.of(34_750, "KES"), "partial:" + partial.id());
        repayments.repay(paid.id(), paid.borrowerId(), RepaymentService.Channel.WALLET,
                fundRepayment(paid), "full:" + paid.id());
        jdbc.sql("UPDATE lending_installment SET penalty_due = principal_due - 1 WHERE loan_id = :id AND seq = 1")
                .param("id", capped.id()).update();

        jobs.run(today);
        assertThat(penalty(partial)).isEqualTo(100);
        assertThat(penalty(paid)).isZero();
        assertThat(loans.findById(paid.id()).orElseThrow().status()).isEqualTo(Loan.Status.REPAID);
        assertThat(penalty(capped)).isEqualTo(75_000);
        assertThat(penalty(dueToday)).isZero();
    }

    @Test
    void futureDatesAreRefusedOutsideDev() {
        var tomorrow = LocalDate.now(clock).plusDays(1);
        assertThatThrownBy(() -> admin.runEndOfDay(tomorrow))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class,
                        e -> assertThat(e.code()).isEqualTo("future_business_date"));
        assertThat(jobs.history(null)).isEmpty();
        assertThat(worker(LocalTime.NOON, "dev").run(tomorrow).ran()).isTrue();
    }

    private LoanDailyJobs worker(LocalTime time, String profile) {
        return worker(time, profile, new SimpleMeterRegistry());
    }

    private LoanDailyJobs worker(LocalTime time, String profile, MeterRegistry workerMetrics) {
        var env = new MockEnvironment();
        env.setActiveProfiles(profile);
        var instant = LocalDate.now(clock).atTime(time).atZone(clock.getZone()).toInstant();
        return new LoanDailyJobs(runs, jdbc, loans, properties, publisher, tx,
                Clock.fixed(instant, clock.getZone()), env, workerMetrics);
    }

    private Loan active(LocalDate firstDue) {
        var loan = accepted(registerAgent(PRINCIPAL), false);
        pool.fund(PRINCIPAL, loan.id().toString());
        saga.disburse(loan.id());
        jdbc.sql("UPDATE lending_installment SET due_date = :due WHERE loan_id = :id AND seq = 1")
                .param("due", firstDue).param("id", loan.id()).update();
        return loan;
    }

    private long penalty(Loan loan) {
        return jdbc.sql("SELECT sum(penalty_due) FROM lending_installment WHERE loan_id = :id")
                .param("id", loan.id()).query(Long.class).single();
    }
}
