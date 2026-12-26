package com.samwan.kibetipay.shared.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class OutboxMetrics {

    private final JdbcClient jdbc;
    private volatile double ageSeconds = Double.NaN;

    OutboxMetrics(JdbcClient jdbc, MeterRegistry metrics) {
        this.jdbc = jdbc;
        Gauge.builder("kibetipay.outbox.oldest.outstanding.age", this, metricsState -> metricsState.ageSeconds)
                .baseUnit("seconds").register(metrics);
    }

    @Scheduled(fixedDelayString = "PT30S")
    void refresh() {
        ageSeconds = jdbc.sql("""
                SELECT greatest(0, floor(extract(epoch FROM now() - min(publication_date))))::bigint
                FROM event_publication WHERE completion_date IS NULL
                """).query(Long.class).single();
    }
}
