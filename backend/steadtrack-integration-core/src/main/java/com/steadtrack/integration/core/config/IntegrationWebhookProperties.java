package com.steadtrack.integration.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 集成入站 Webhook 治理策略配置。
 */
@ConfigurationProperties(prefix = "steadtrack.integrations.webhook")
public class IntegrationWebhookProperties {

    /** Webhook 请求体最大字节数。 */
    private int maxBodyBytes = 5242880;

    /** Webhook 时间戳防重放允许偏差窗口（秒）。 */
    private long timestampWindowSeconds = 300L;

    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    public long getTimestampWindowSeconds() {
        return timestampWindowSeconds;
    }

    public void setTimestampWindowSeconds(long timestampWindowSeconds) {
        this.timestampWindowSeconds = timestampWindowSeconds;
    }
}
