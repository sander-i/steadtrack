// SPDX-License-Identifier: MIT
package com.steadtrack.common.util;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * traceId 相关常量与解析工具。
 *
 * <p>P0 仅包含 {@link com.steadtrack.common.web.TraceIdFilter}、统一响应与异常处理所需的最小能力。
 * 月界计算、ETag、CSV 等工具留到对应阶段。</p>
 */
public final class TraceIds {

    /** MDC 中 traceId 的键名（logback pattern 与 JSON encoder 共用）。 */
    public static final String MDC_KEY = "traceId";

    /** 请求/响应头名称。 */
    public static final String HEADER = "X-Request-Id";

    /** MDC 中当前登录用户 ID 的键名（架构设计 §9.4）。 */
    public static final String USER_ID_KEY = "userId";

    /** 允许的请求 ID：1–64 位字母、数字或连字符。 */
    private static final Pattern VALID_REQUEST_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private TraceIds() {
    }

    /**
     * 返回当前线程 MDC 中的 traceId，可能为 {@code null}（例如非请求线程）。
     */
    public static String current() {
        return MDC.get(MDC_KEY);
    }

    /**
     * 校验并返回请求 ID；不合法（含空值、超长、非法字符）时生成 UUID。
     */
    public static String resolve(String candidate) {
        if (candidate != null && VALID_REQUEST_ID.matcher(candidate).matches()) {
            return candidate;
        }
        return UUID.randomUUID().toString();
    }
}