// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Docmost 外链配置（STEADTRACK-33）。
 *
 * <p>基址与只读 Token 仅由服务端环境变量 / 配置文件注入；Token 不写入日志、
 * 响应或数据库。默认基址 {@code https://docmost.example.com}。</p>
 */
@Component
@ConfigurationProperties(prefix = "steadtrack.docmost")
public class DocmostProperties {

    /** Docmost 基址（白名单源）；默认 https://docmost.example.com。 */
    private String baseUrl = "https://docmost.example.com";

    /** 只读服务账号 Token；为空时跳过外部请求并按解析失败重试。 */
    private String token = "";

    /** 页面详情接口路径（相对基址）；实际版本路径尚未验证，可配置覆盖。 */
    private String pageInfoPath = "/api/pages/info";

    /** 认证请求头名称；默认 Authorization。 */
    private String authHeader = "Authorization";

    /** 认证方案前缀；默认 Bearer（Token 已带前缀时不再重复拼接）。 */
    private String authScheme = "Bearer";

    /** 单次 HTTP 请求/连接超时；默认 2 秒。 */
    private Duration timeout = Duration.ofSeconds(2);

    /** 响应体上限（字节）；超出按失败处理。 */
    private int maxResponseBytes = 65536;

    /** 单工作项最多保留自动外链数；上限 50。 */
    private int maxLinks = 50;

    /** 相同文档成功标题的短时缓存时长。 */
    private Duration shortCacheTtl = Duration.ofMinutes(5);

    /** 已解析标题 TTL；超过后由每日任务刷新。 */
    private Duration titleTtl = Duration.ofHours(24);

    /** 失败重试基础间隔（毫秒）；重试任务固定延迟扫描。默认 60 秒。 */
    private long retryIntervalMs = 60_000L;

    /** 每日标题刷新时间（cron）。 */
    private String refreshCron = "0 50 3 * * *";

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getPageInfoPath() {
        return pageInfoPath;
    }

    public void setPageInfoPath(String pageInfoPath) {
        this.pageInfoPath = pageInfoPath;
    }

    public String getAuthHeader() {
        return authHeader;
    }

    public void setAuthHeader(String authHeader) {
        this.authHeader = authHeader;
    }

    public String getAuthScheme() {
        return authScheme;
    }

    public void setAuthScheme(String authScheme) {
        this.authScheme = authScheme;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }

    public int getMaxLinks() {
        return maxLinks;
    }

    public void setMaxLinks(int maxLinks) {
        this.maxLinks = maxLinks;
    }

    public Duration getShortCacheTtl() {
        return shortCacheTtl;
    }

    public void setShortCacheTtl(Duration shortCacheTtl) {
        this.shortCacheTtl = shortCacheTtl;
    }

    public Duration getTitleTtl() {
        return titleTtl;
    }

    public void setTitleTtl(Duration titleTtl) {
        this.titleTtl = titleTtl;
    }

    public long getRetryIntervalMs() {
        return retryIntervalMs;
    }

    public void setRetryIntervalMs(long retryIntervalMs) {
        this.retryIntervalMs = retryIntervalMs;
    }

    public String getRefreshCron() {
        return refreshCron;
    }

    public void setRefreshCron(String refreshCron) {
        this.refreshCron = refreshCron;
    }
}
