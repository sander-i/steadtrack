package com.steadtrack.integration.core.http;

import com.steadtrack.integration.core.config.IntegrationHttpProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 按连接维度隔离的 Resilience4j 限流、熔断与指数退避重试注册表。
 *
 * <p>同时跟踪上游响应头反馈的外部限流冷却窗口（例如 GitHub/GitLab {@code X-RateLimit-Remaining=0}）。</p>
 */
public class ConnectionResilienceRegistry {

    private final IntegrationHttpProperties properties;
    private final Clock clock;
    private final ConcurrentMap<Long, ConnectionResilience> registry = new ConcurrentHashMap<>();

    /**
     * 使用系统 UTC 时钟构建连接弹性注册表。
     *
     * @param properties 出站 HTTP 治理配置
     */
    public ConnectionResilienceRegistry(IntegrationHttpProperties properties) {
        this(properties, Clock.systemUTC());
    }

    /**
     * 构建连接弹性注册表（支持注入自定义时钟以便测试）。
     *
     * @param properties 出站 HTTP 治理配置
     * @param clock 时钟实例
     */
    public ConnectionResilienceRegistry(IntegrationHttpProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 获取或创建指定连接的限流器。
     *
     * @param connectionId 连接主键 ID
     * @return 该连接独占的 {@link RateLimiter}
     */
    public RateLimiter rateLimiter(long connectionId) {
        return getOrCreate(connectionId).rateLimiter;
    }

    /**
     * 获取或创建指定连接的熔断器。
     *
     * @param connectionId 连接主键 ID
     * @return 该连接独占的 {@link CircuitBreaker}
     */
    public CircuitBreaker circuitBreaker(long connectionId) {
        return getOrCreate(connectionId).circuitBreaker;
    }

    /**
     * 获取或创建指定连接的重试器（采用 Full Jitter 指数退避）。
     *
     * @param connectionId 连接主键 ID
     * @return 该连接独占的 {@link Retry}
     */
    public Retry retry(long connectionId) {
        return getOrCreate(connectionId).retry;
    }

    /**
     * 记录上游响应头反馈的限流配额状态；若剩余配额 {@code <= 0}，则暂停至重置时间戳。
     *
     * @param connectionId 连接主键 ID
     * @param remaining 上游剩余配额
     * @param resetEpochSeconds 配额重置 Unix 秒级时间戳
     */
    public void recordRateLimitFeedback(long connectionId, int remaining, long resetEpochSeconds) {
        ConnectionResilience holder = getOrCreate(connectionId);
        if (remaining <= 0) {
            long resetEpochMs = Math.multiplyExact(resetEpochSeconds, 1000L);
            if (resetEpochMs > clock.millis()) {
                holder.externalPauseUntilEpochMs = resetEpochMs;
            }
        } else {
            holder.externalPauseUntilEpochMs = 0L;
        }
    }

    /**
     * 判断指定连接当前是否处于上游限流暂停窗口内。
     *
     * @param connectionId 连接主键 ID
     * @return 若仍需暂停则返回 {@code true}
     */
    public boolean isExternallyRateLimited(long connectionId) {
        ConnectionResilience holder = registry.get(connectionId);
        if (holder == null) {
            return false;
        }
        return clock.millis() < holder.externalPauseUntilEpochMs;
    }

    /**
     * 查询指定连接当前熔断器状态名称。
     *
     * @param connectionId 连接主键 ID
     * @return 状态名称（例如 {@code CLOSED}、{@code OPEN}、{@code HALF_OPEN}）
     */
    public String circuitState(long connectionId) {
        ConnectionResilience holder = registry.get(connectionId);
        if (holder == null) {
            return CircuitBreaker.State.CLOSED.name();
        }
        return holder.circuitBreaker.getState().name();
    }

    /**
     * 清理指定连接的弹性状态缓存（例如连接删除或配置热更新后）。
     *
     * @param connectionId 连接主键 ID
     */
    public void evict(long connectionId) {
        registry.remove(connectionId);
    }

    private ConnectionResilience getOrCreate(long connectionId) {
        return registry.computeIfAbsent(connectionId, this::createHolder);
    }

    private ConnectionResilience createHolder(long connectionId) {
        String suffix = "conn-" + connectionId;

        int limitForPeriod = Math.max(1, properties.getRateLimitForPeriod());
        int periodSeconds = Math.max(1, properties.getRateLimitPeriodSeconds());
        RateLimiterConfig rateLimiterConfig = RateLimiterConfig.custom()
                .limitForPeriod(limitForPeriod)
                .limitRefreshPeriod(Duration.ofSeconds(periodSeconds))
                .timeoutDuration(Duration.ZERO)
                .build();
        RateLimiter rateLimiter = RateLimiter.of("integration-rl-" + suffix, rateLimiterConfig);

        int slidingWindowSize = Math.max(1, properties.getCircuitSlidingWindowSize());
        int waitDurationSeconds = Math.max(1, properties.getCircuitWaitDurationSeconds());
        float failureRate = properties.getCircuitFailureRateThreshold();
        CircuitBreakerConfig circuitConfig = CircuitBreakerConfig.custom()
                .failureRateThreshold(failureRate)
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(slidingWindowSize)
                .minimumNumberOfCalls(slidingWindowSize)
                .waitDurationInOpenState(Duration.ofSeconds(waitDurationSeconds))
                .permittedNumberOfCallsInHalfOpenState(2)
                .build();
        CircuitBreaker circuitBreaker = CircuitBreaker.of("integration-cb-" + suffix, circuitConfig);

        int maxAttempts = Math.max(1, properties.getRetryMaxAttempts());
        long baseBackoffMs = Math.max(1L, properties.getRetryBaseBackoffMs());
        RetryConfig retryConfig = RetryConfig.custom()
                .maxAttempts(maxAttempts)
                .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(
                        Duration.ofMillis(baseBackoffMs), 2.0d, 1.0d))
                .retryOnResult(result -> result instanceof RetryDecision decision && decision.shouldRetry())
                .retryOnException(ex -> ex instanceof RetryableTransportException)
                .build();
        Retry retry = Retry.of("integration-retry-" + suffix, retryConfig);

        return new ConnectionResilience(rateLimiter, circuitBreaker, retry);
    }

    /**
     * 供 {@link IntegrationHttpExecutor} 与 {@link Retry} 协作判断结果是否需要重试的内部契约。
     */
    interface RetryDecision {

        /**
         * 当前调用结果是否应继续重试。
         *
         * @return 需要重试返回 {@code true}
         */
        boolean shouldRetry();
    }

    /**
     * 可重试的网络/超时传输异常包装。
     */
    static final class RetryableTransportException extends RuntimeException {

        RetryableTransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class ConnectionResilience {

        private final RateLimiter rateLimiter;
        private final CircuitBreaker circuitBreaker;
        private final Retry retry;
        private volatile long externalPauseUntilEpochMs;

        private ConnectionResilience(RateLimiter rateLimiter, CircuitBreaker circuitBreaker, Retry retry) {
            this.rateLimiter = rateLimiter;
            this.circuitBreaker = circuitBreaker;
            this.retry = retry;
        }
    }
}
