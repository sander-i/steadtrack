package com.steadtrack.health.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.health.config.HealthRateLimitProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * 固定窗口限流器单测：阈值、Retry-After、窗口恢复与按 key 隔离。
 */
class HealthRateLimiterTest {

    @Test
    void allowsUntilLimitThenRejectsWithRetryAfter() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-17T00:00:00Z"));
        HealthRateLimiter limiter = new HealthRateLimiter(properties(2, Duration.ofSeconds(10)),
                clock);

        assertThat(limiter.tryAcquire("203.0.113.10").allowed()).isTrue();
        clock.set(Instant.parse("2026-12-17T00:00:02Z"));
        assertThat(limiter.tryAcquire("203.0.113.10").allowed()).isTrue();

        HealthRateLimiter.Decision denied = limiter.tryAcquire("203.0.113.10");
        assertThat(denied.allowed()).isFalse();
        // 窗口从首次请求开始，已过 2s，剩余 8s。
        assertThat(denied.retryAfterSeconds()).isEqualTo(8L);
    }

    @Test
    void recoversAfterWindowElapses() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-17T00:00:00Z"));
        HealthRateLimiter limiter = new HealthRateLimiter(properties(1, Duration.ofSeconds(5)),
                clock);

        assertThat(limiter.tryAcquire("203.0.113.11").allowed()).isTrue();
        assertThat(limiter.tryAcquire("203.0.113.11").allowed()).isFalse();

        clock.set(Instant.parse("2026-12-17T00:00:05Z"));
        assertThat(limiter.tryAcquire("203.0.113.11").allowed()).isTrue();
    }

    @Test
    void keysAreIsolatedAndBlankKeyFallsBackToUnknown() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-17T00:00:00Z"));
        HealthRateLimiter limiter = new HealthRateLimiter(properties(1, Duration.ofSeconds(60)),
                clock);

        assertThat(limiter.tryAcquire("203.0.113.12").allowed()).isTrue();
        assertThat(limiter.tryAcquire("203.0.113.12").allowed()).isFalse();
        assertThat(limiter.tryAcquire("203.0.113.13").allowed()).isTrue();

        assertThat(limiter.tryAcquire(null).allowed()).isTrue();
        assertThat(limiter.tryAcquire("  ").allowed()).isFalse();
    }

    @Test
    void retryAfterIsAtLeastOneSecondForSubSecondRemainder() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-17T00:00:00Z"));
        HealthRateLimiter limiter = new HealthRateLimiter(properties(1, Duration.ofSeconds(5)),
                clock);

        assertThat(limiter.tryAcquire("203.0.113.14").allowed()).isTrue();
        clock.set(Instant.parse("2026-12-17T00:00:04.900Z"));
        HealthRateLimiter.Decision denied = limiter.tryAcquire("203.0.113.14");
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(1L);
    }

    private static HealthRateLimitProperties properties(int maxRequests, Duration window) {
        HealthRateLimitProperties properties = new HealthRateLimitProperties();
        properties.setMaxRequests(maxRequests);
        properties.setWindow(window);
        return properties;
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void set(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
