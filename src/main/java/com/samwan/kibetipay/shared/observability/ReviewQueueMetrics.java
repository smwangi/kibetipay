package com.samwan.kibetipay.shared.observability;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.scheduling.annotation.Scheduled;

/** Sample once per interval, independently of how often a monitoring client scrapes. */
public final class ReviewQueueMetrics {
    public record Sample(double pending, double oldestSeconds) {}

    private record Snapshot(Sample sample, long startedAtNanos) {}

    private static final long MAX_AGE_NANOS = Duration.ofMinutes(2).toNanos();
    private static final Sample UNKNOWN = new Sample(Double.NaN, Double.NaN);
    private final Clock clock;
    private final Supplier<Sample> read;
    private volatile Snapshot latest;

    public ReviewQueueMetrics(MeterRegistry registry, String queue, Supplier<Sample> read) {
        this.clock = registry.config().clock();
        this.read = read;
        Gauge.builder("kibetipay.review.pending", this, metrics -> metrics.current().pending())
                .tag("queue", queue)
                .register(registry);
        Gauge.builder("kibetipay.review.oldest", this, metrics -> metrics.current().oldestSeconds())
                .baseUnit("seconds")
                .tag("queue", queue)
                .register(registry);
    }

    private Sample current() {
        Snapshot snapshot = latest;
        if (snapshot == null || clock.monotonicTime() - snapshot.startedAtNanos() >= MAX_AGE_NANOS) {
            return UNKNOWN;
        }
        return snapshot.sample();
    }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT30S")
    public void refresh() {
        long startedAtNanos = clock.monotonicTime();
        try {
            latest = new Snapshot(read.get(), startedAtNanos);
        } catch (RuntimeException failure) {
            latest = null;
            throw failure;
        }
    }
}
