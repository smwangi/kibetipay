package com.samwan.kibetipay.customer.internal;

import com.samwan.kibetipay.shared.error.DomainException;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Caps lookups per user per minute, so the lookup confirms a person you already know rather than
 * letting someone test thousands of numbers to see who is a customer. In-memory and per instance:
 * with several instances, the effective limit is this times the instance count.
 */
@Component
class LookupRateLimiter {

    static final int PER_MINUTE = 30;

    private record Window(long minute, int count) {}

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final Clock clock;

    LookupRateLimiter(Clock clock) {
        this.clock = clock;
    }

    void acquire(String userId) {
        long minute = clock.millis() / 60_000;
        Window w = windows.compute(userId, (k, old) ->
                old == null || old.minute() != minute ? new Window(minute, 1) : new Window(minute, old.count() + 1));
        if (w.count() > PER_MINUTE) {
            throw new DomainException.TooManyRequests("too_many_lookups",
                    "Too many lookups. Wait a minute and try again.");
        }
        if (windows.size() > 10_000) {
            windows.values().removeIf(old -> old.minute() < minute);
        }
    }
}
