package com.samwan.kibetipay.shared.observability;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Supplier;
import org.springframework.scheduling.annotation.Scheduled;

/** Sample once per interval, independently of how often a monitoring client scrapes. */
public final class ReviewQueueMetrics {
    public record Sample(double pending, double oldestSeconds) {}

    private static final Sample UNKNOWN = new Sample(Double.NaN, Double.NaN);
    private final Supplier<Sample> read;
    private volatile Sample sample = UNKNOWN;

    public ReviewQueueMetrics(MeterRegistry registry, String queue, Supplier<Sample> read) {
        this.read = read;
        Gauge.builder("kibetipay.review.pending", this, metrics -> metrics.sample.pending())
                .tag("queue", queue)
                .register(registry);
        Gauge.builder("kibetipay.review.oldest", this, metrics -> metrics.sample.oldestSeconds())
                .baseUnit("seconds")
                .tag("queue", queue)
                .register(registry);
    }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT30S")
    public void refresh() {
        try {
            sample = read.get();
        } catch (RuntimeException failure) {
            sample = UNKNOWN;
            throw failure;
        }
    }
}
