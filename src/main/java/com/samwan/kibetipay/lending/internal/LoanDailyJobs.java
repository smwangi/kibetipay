package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.lending.LendingEvents.LoanDefaulted;
import com.samwan.kibetipay.shared.error.DomainException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class LoanDailyJobs {

    private static final Logger log = LoggerFactory.getLogger(LoanDailyJobs.class);
    private static final LocalTime CUTOFF = LocalTime.of(0, 30);

    private final LoanJobRuns runs;
    private final JdbcClient jdbc;
    private final LoanRepository loans;
    private final LendingProperties props;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final boolean simulation;
    private final Counter completedRuns;
    private final Counter failedRuns;
    private final AtomicLong lastCatchUp = new AtomicLong();

    LoanDailyJobs(LoanJobRuns runs, JdbcClient jdbc, LoanRepository loans, LendingProperties props,
                  ApplicationEventPublisher events, TransactionTemplate tx, Clock clock,
                  Environment environment, MeterRegistry metrics) {
        this.runs = runs;
        this.jdbc = jdbc;
        this.loans = loans;
        this.props = props;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
        this.simulation = environment.matchesProfiles("dev & !prod");
        this.completedRuns = metrics.counter("kibetipay.lending.eod.runs", "result", "completed");
        this.failedRuns = metrics.counter("kibetipay.lending.eod.runs", "result", "failed");
        Gauge.builder("kibetipay.lending.eod.last.catchup", lastCatchUp, AtomicLong::get)
                .baseUnit("seconds").description("Last successful scheduled loan catch-up check").register(metrics);
    }

    @Scheduled(cron = "${app.lending.eod-cron:0 */5 * * * *}", zone = "Africa/Nairobi")
    void nightly() {
        var now = LocalDateTime.now(clock);
        run(now.toLocalTime().isBefore(CUTOFF) ? now.toLocalDate().minusDays(1) : now.toLocalDate());
        lastCatchUp.set(clock.instant().getEpochSecond());
    }

    record Result(LocalDate businessDate, boolean ran, int newlyOverdue, int penalised, int defaulted) {}

    List<LoanJobRuns.Run> history(LocalDate before) {
        return runs.history(before);
    }

    Result run(LocalDate through) {
        var today = LocalDate.now(clock);
        if (through.isAfter(today) && !simulation) {
            throw new DomainException.RuleViolation("future_business_date", "Future business dates are only allowed in dev");
        }
        Result result = new Result(through, false, 0, 0, 0);
        for (var date : runs.pending(through, today)) {
            var completed = process(date);
            if (date.equals(through)) {
                result = completed;
            }
        }
        return result;
    }

    private Result process(LocalDate date) {
        runs.start(date);
        Optional<Result> result;
        try {
            do {
                result = tx.execute(s -> step(date));
            } while (result.isEmpty());
        } catch (RuntimeException failure) {
            try {
                runs.failed(date, failure);
            } catch (DataAccessException unavailable) {
                failure.addSuppressed(unavailable);
            }
            log.atError().addKeyValue("event", "loan.eod.failed").addKeyValue("businessDate", date)
                    .setCause(failure).log("Loan processing interrupted; retry from the last committed loan");
            failedRuns.increment();
            throw failure;
        }
        var completed = result.orElseThrow();
        if (completed.ran()) {
            log.atInfo().addKeyValue("event", "loan.eod.completed").log("Loan processing finished: {}", completed);
            completedRuns.increment();
        }
        return completed;
    }

    /** Empty means a loan was checkpointed; release both locks before taking the next one. */
    private Optional<Result> step(LocalDate date) {
        var run = runs.lock(date);
        if (run.closed()) {
            return Optional.of(new Result(date, false, 0, 0, 0));
        }
        var next = jdbc.sql("""
                SELECT l.id FROM lending_loan l
                WHERE l.status IN ('ACTIVE', 'DEFAULTED')
                  AND (cast(:after AS uuid) IS NULL OR l.id > :after)
                  AND EXISTS (SELECT 1 FROM lending_installment i
                      WHERE i.loan_id = l.id AND i.due_date < :date
                        AND (i.status = 'DUE' OR (i.status = 'OVERDUE' AND l.status = 'ACTIVE')))
                ORDER BY l.id LIMIT 1
                """).param("after", run.lastLoanId()).param("date", date).query(UUID.class).optional();
        if (next.isEmpty()) {
            runs.complete(date);
            return Optional.of(new Result(date, true, run.newlyOverdue(), run.penalised(), run.defaulted()));
        }
        var loan = loans.findForUpdate(next.get()).orElseThrow();
        var changes = loan.processDay(date, props.defaultAfterDays());
        if (changes.defaulted()) {
            events.publishEvent(new LoanDefaulted(loan.id(), loan.borrowerId(), loan.agentId(),
                    loan.outstanding(), loan.currency(), Instant.now(clock)));
        }
        runs.advance(date, loan.id(), changes);
        return Optional.empty();
    }
}
