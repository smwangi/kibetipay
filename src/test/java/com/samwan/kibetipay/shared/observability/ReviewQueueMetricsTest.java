package com.samwan.kibetipay.shared.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ReviewQueueMetricsTest {
    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    private final ArrayDeque<Supplier<ReviewQueueMetrics.Sample>> reads = new ArrayDeque<>();
    private final ReviewQueueMetrics metrics = new ReviewQueueMetrics(registry, "loan", () -> reads.remove().get());

    @Test
    void expiresDuringAStalledReadAndRejectsItsLateResult() {
        assertUnknown();
        reads.add(() -> new ReviewQueueMetrics.Sample(0, 0));
        metrics.refresh();
        clock.add(Duration.ofMinutes(1));
        assertThat(depth()).isZero();
        assertThat(age()).isZero();

        reads.add(() -> {
            clock.add(Duration.ofMinutes(1));
            assertUnknown();
            clock.add(Duration.ofMinutes(1));
            return new ReviewQueueMetrics.Sample(0, 0);
        });
        metrics.refresh();
        assertUnknown();

        reads.add(() -> new ReviewQueueMetrics.Sample(2, 90));
        metrics.refresh();
        assertThat(depth()).isEqualTo(2);
        assertThat(age()).isEqualTo(90);
        clock.add(Duration.ofMinutes(2));
        assertUnknown();
    }

    @Test
    void failedReadInvalidatesBothGaugesImmediately() {
        reads.add(() -> new ReviewQueueMetrics.Sample(0, 0));
        metrics.refresh();
        reads.add(() -> {
            throw new IllegalStateException();
        });
        assertThatThrownBy(metrics::refresh).isInstanceOf(IllegalStateException.class);
        assertUnknown();
    }

    private void assertUnknown() {
        assertThat(depth()).isNaN();
        assertThat(age()).isNaN();
    }

    private double depth() {
        return registry.get("kibetipay.review.pending").gauge().value();
    }

    private double age() {
        return registry.get("kibetipay.review.oldest").gauge().value();
    }
}
