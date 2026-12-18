package com.samwan.kibetipay.transfer.internal.query;

import com.samwan.kibetipay.shared.observability.ReviewQueueMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
class TransferReviewMetrics {
    @Bean
    ReviewQueueMetrics transferReviewQueue(MeterRegistry registry, JdbcClient jdbc) {
        return new ReviewQueueMetrics(registry, "transfer", () -> jdbc.sql("""
                SELECT count(*) AS pending, greatest(0, extract(epoch FROM now() - min(updated_at))) AS oldest_seconds
                FROM transfer WHERE status = 'IN_REVIEW'
                """).query(ReviewQueueMetrics.Sample.class).single());
    }

    @Bean
    ReviewQueueMetrics reversalReviewQueue(MeterRegistry registry, JdbcClient jdbc) {
        return new ReviewQueueMetrics(registry, "reversal", () -> jdbc.sql("""
                SELECT count(*) AS pending, greatest(0, extract(epoch FROM now() - min(requested_at))) AS oldest_seconds
                FROM transfer_reversal WHERE status = 'PENDING'
                """).query(ReviewQueueMetrics.Sample.class).single());
    }
}
