package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.shared.observability.ReviewQueueMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration(proxyBeanMethods = false)
class LoanReviewMetrics {
    @Bean
    ReviewQueueMetrics loanReviewQueue(MeterRegistry registry, JdbcClient jdbc) {
        return new ReviewQueueMetrics(registry, "loan", () -> jdbc.sql("""
                SELECT count(*) AS pending,
                       CASE WHEN count(review_started_at) < count(*) THEN 'NaN'::float8
                            ELSE greatest(0, extract(epoch FROM now() - min(review_started_at)))
                       END AS oldest_seconds
                FROM lending_loan WHERE status = 'IN_REVIEW'
                """).query(ReviewQueueMetrics.Sample.class).single());
    }
}
