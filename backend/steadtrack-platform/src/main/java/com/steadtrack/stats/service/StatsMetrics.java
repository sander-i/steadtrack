// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 统计口径的小工具：比率计算与上限截断（架构设计 §6.8 / ADR-14）。
 */
public final class StatsMetrics {

    private static final Logger log = LoggerFactory.getLogger(StatsMetrics.class);

    private StatsMetrics() {
    }

    /**
     * 完成率 = 去重完成项数 /（期初未完成 + 当期新增），4 位小数，上限 1.0。
     *
     * <p>口径正确时分子 ≤ 分母；超过 1 说明数据异常（如期初快照缺失），
     * 截断并打 WARN，避免页面出现 120%。</p>
     *
     * @return 分母 ≤ 0 时返回 {@code null}
     */
    public static BigDecimal doneRate(long doneItemCnt, long denominator) {
        if (denominator <= 0) {
            return null;
        }
        BigDecimal raw = BigDecimal.valueOf(doneItemCnt)
                .divide(BigDecimal.valueOf(denominator), 4, RoundingMode.HALF_UP);
        if (raw.compareTo(BigDecimal.ONE) > 0) {
            log.warn("doneRate {} exceeds 1.0 (doneItemCnt={}, denominator={}); capped",
                    raw, doneItemCnt, denominator);
            return BigDecimal.ONE.setScale(4, RoundingMode.HALF_UP);
        }
        return raw;
    }

    /**
     * 普通比率（逾期率、重开率等），4 位小数；分母 0 → {@code null}。
     */
    public static BigDecimal rate(long numerator, long denominator) {
        if (denominator <= 0) {
            return null;
        }
        return BigDecimal.valueOf(numerator)
                .divide(BigDecimal.valueOf(denominator), 4, RoundingMode.HALF_UP);
    }
}