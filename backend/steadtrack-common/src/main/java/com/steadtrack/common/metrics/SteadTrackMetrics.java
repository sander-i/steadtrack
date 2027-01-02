// SPDX-License-Identifier: MIT
package com.steadtrack.common.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/**
 * 关键运维指标（P6 可观测）：登录失败、HTTP 409、统计重建、CSV 导出。
 *
 * <p>标签只使用低基数枚举（reason / code / trigger / type / result），
 * 不放用户名、项目 key 等用户输入，避免高基数与 PII（架构设计 §9.4）。</p>
 *
 * <p>指标经 actuator 的 {@code /actuator/metrics} 暴露，仅供容器内排查，
 * 不经 nginx 对外暴露。</p>
 */
@Component
public class SteadTrackMetrics {

    /** 登录失败计数；tag {@code reason=bad_credentials|locked}。 */
    public static final String LOGIN_FAILURE = "steadtrack.auth.login.failure";

    /** HTTP 409 计数；tag {@code code=<业务错误码>}。 */
    public static final String HTTP_CONFLICT = "steadtrack.http.conflict";

    /** 统计重建耗时；tag {@code trigger=manual|nightly|hourly|archive}。 */
    public static final String STATS_REBUILD = "steadtrack.stats.rebuild";

    /** 统计重建失败计数；tag {@code trigger}。 */
    public static final String STATS_REBUILD_FAILURE = "steadtrack.stats.rebuild.failure";

    /** CSV 导出耗时；tag {@code type=monthly|annual|items|invalid, result=ok|error}。 */
    public static final String STATS_EXPORT = "steadtrack.stats.export";

    /** 外部集成出站调用耗时；tag {@code vendor, outcome}。 */
    public static final String INTEGRATION_CALL = "steadtrack.integration.call";

    /** Webhook 入站计数；tag {@code vendor, outcome}。 */
    public static final String INTEGRATION_WEBHOOK = "steadtrack.integration.webhook";

    private final MeterRegistry registry;

    public SteadTrackMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录一次登录失败。
     *
     * @param reason {@code bad_credentials}（用户不存在/停用/密码错误）或 {@code locked}
     */
    public void loginFailure(String reason) {
        Counter.builder(LOGIN_FAILURE)
                .description("Login failures by reason")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }

    /**
     * 记录一次 HTTP 409 响应。
     *
     * @param code 业务错误码（低基数）
     */
    public void httpConflict(int code) {
        Counter.builder(HTTP_CONFLICT)
                .description("HTTP 409 responses by business code")
                .tag("code", Integer.toString(code))
                .register(registry)
                .increment();
    }

    /**
     * 开始一次计时（重建/导出共用）。
     */
    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    /**
     * 记录一次统计重建：耗时 timer + 失败 counter。
     */
    public void recordRebuild(Timer.Sample sample, String trigger, boolean success) {
        sample.stop(Timer.builder(STATS_REBUILD)
                .description("Stats rebuild duration")
                .tag("trigger", trigger)
                .register(registry));
        if (!success) {
            Counter.builder(STATS_REBUILD_FAILURE)
                    .description("Stats rebuild failures")
                    .tag("trigger", trigger)
                    .register(registry)
                    .increment();
        }
    }

    /**
     * 记录一次 CSV 导出：耗时 timer（计数即导出次数）。
     */
    public void recordExport(Timer.Sample sample, String type, boolean success) {
        sample.stop(Timer.builder(STATS_EXPORT)
                .description("CSV export duration")
                .tag("type", type)
                .tag("result", success ? "ok" : "error")
                .register(registry));
    }

    /**
     * 记录一次外部集成出站调用耗时与结果。
     *
     * @param vendor 厂商标识
     * @param outcome 结果分类（SUCCESS / RETRY / RATE_LIMITED / CIRCUIT_OPEN / FAILED）
     * @param durationMs 耗时毫秒数
     */
    public void recordIntegrationCall(String vendor, String outcome, long durationMs) {
        Timer.builder(INTEGRATION_CALL)
                .description("Outbound integration call duration")
                .tag("vendor", safeTag(vendor))
                .tag("outcome", safeTag(outcome))
                .register(registry)
                .record(java.time.Duration.ofMillis(Math.max(0L, durationMs)));
    }

    /**
     * 记录一次 Webhook 入站事件处理结果。
     *
     * @param vendor 厂商标识
     * @param outcome 结果分类（accepted / duplicate / rejected / failed）
     */
    public void recordWebhook(String vendor, String outcome) {
        Counter.builder(INTEGRATION_WEBHOOK)
                .description("Inbound webhook count by vendor and outcome")
                .tag("vendor", safeTag(vendor))
                .tag("outcome", safeTag(outcome))
                .register(registry)
                .increment();
    }

    private static String safeTag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.trim().toLowerCase(java.util.Locale.ROOT);
    }
}