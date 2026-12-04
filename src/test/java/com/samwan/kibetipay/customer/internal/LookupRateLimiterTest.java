package com.samwan.kibetipay.customer.internal;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.shared.error.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LookupRateLimiterTest {

    private static Clock at(String instant) {
        return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    }

    @Test
    void allowsThirtyAMinutePerUserThenRefuses() {
        var limiter = new LookupRateLimiter(at("2026-12-04T10:00:10Z"));
        for (int i = 0; i < LookupRateLimiter.PER_MINUTE; i++) {
            limiter.acquire("alice");
        }
        assertThatThrownBy(() -> limiter.acquire("alice"))
                .isInstanceOfSatisfying(DomainException.TooManyRequests.class, e ->
                        org.assertj.core.api.Assertions.assertThat(e.code()).isEqualTo("too_many_lookups"));
        assertThatCode(() -> limiter.acquire("bob")).as("limits are per user").doesNotThrowAnyException();
    }

    @Test
    void theNextMinuteStartsAfresh() {
        var clock = new MovableClock(Instant.parse("2026-12-04T10:00:59Z"));
        var limiter = new LookupRateLimiter(clock);
        for (int i = 0; i < LookupRateLimiter.PER_MINUTE; i++) {
            limiter.acquire("alice");
        }
        assertThatThrownBy(() -> limiter.acquire("alice")).isInstanceOf(DomainException.TooManyRequests.class);
        clock.now = Instant.parse("2026-12-04T10:01:00Z");
        assertThatCode(() -> limiter.acquire("alice")).doesNotThrowAnyException();
    }

    private static final class MovableClock extends Clock {
        Instant now;

        MovableClock(Instant now) {
            this.now = now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
