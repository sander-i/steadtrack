package com.steadtrack.integration.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 集成出站 HTTP 治理策略配置（超时、响应体限额、重定向、限流、熔断与重试）。
 */
@ConfigurationProperties(prefix = "steadtrack.integrations.http")
public class IntegrationHttpProperties {

    /** 连接建立超时（毫秒）。 */
    private int connectTimeoutMs = 5000;

    /** 默认读取/请求超时（毫秒）。 */
    private int readTimeoutMs = 30000;

    /** 默认单次响应体最大字节数。 */
    private int maxResponseBytes = 1048576;

    /** 同源重定向最大跟随次数。 */
    private int maxRedirects = 3;

    /** 限流窗口内允许的最大请求数。 */
    private int rateLimitForPeriod = 60;

    /** 限流刷新周期（秒）。 */
    private int rateLimitPeriodSeconds = 60;

    /** 熔断器失败率阈值（百分比）。 */
    private float circuitFailureRateThreshold = 50.0f;

    /** 熔断器滑动窗口大小（按调用次数计数）。 */
    private int circuitSlidingWindowSize = 10;

    /** 熔断器开启后的等待恢复时长（秒）。 */
    private int circuitWaitDurationSeconds = 30;

    /** 最大尝试次数（含首次调用）。 */
    private int retryMaxAttempts = 3;

    /** 指数退避基础间隔（毫秒）。 */
    private long retryBaseBackoffMs = 200L;

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }

    public int getMaxRedirects() {
        return maxRedirects;
    }

    public void setMaxRedirects(int maxRedirects) {
        this.maxRedirects = maxRedirects;
    }

    public int getRateLimitForPeriod() {
        return rateLimitForPeriod;
    }

    public void setRateLimitForPeriod(int rateLimitForPeriod) {
        this.rateLimitForPeriod = rateLimitForPeriod;
    }

    public int getRateLimitPeriodSeconds() {
        return rateLimitPeriodSeconds;
    }

    public void setRateLimitPeriodSeconds(int rateLimitPeriodSeconds) {
        this.rateLimitPeriodSeconds = rateLimitPeriodSeconds;
    }

    public float getCircuitFailureRateThreshold() {
        return circuitFailureRateThreshold;
    }

    public void setCircuitFailureRateThreshold(float circuitFailureRateThreshold) {
        this.circuitFailureRateThreshold = circuitFailureRateThreshold;
    }

    public int getCircuitSlidingWindowSize() {
        return circuitSlidingWindowSize;
    }

    public void setCircuitSlidingWindowSize(int circuitSlidingWindowSize) {
        this.circuitSlidingWindowSize = circuitSlidingWindowSize;
    }

    public int getCircuitWaitDurationSeconds() {
        return circuitWaitDurationSeconds;
    }

    public void setCircuitWaitDurationSeconds(int circuitWaitDurationSeconds) {
        this.circuitWaitDurationSeconds = circuitWaitDurationSeconds;
    }

    public int getRetryMaxAttempts() {
        return retryMaxAttempts;
    }

    public void setRetryMaxAttempts(int retryMaxAttempts) {
        this.retryMaxAttempts = retryMaxAttempts;
    }

    public long getRetryBaseBackoffMs() {
        return retryBaseBackoffMs;
    }

    public void setRetryBaseBackoffMs(long retryBaseBackoffMs) {
        this.retryBaseBackoffMs = retryBaseBackoffMs;
    }
}
