// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BadRequestException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

/**
 * 统计接口的日期/年份参数解析与校验（契约：非法 → 5001，年份越界 → 5002）。
 *
 * <p>集中处理，避免各接口各写一套导致错误码不一致。</p>
 */
public final class StatsPeriodParser {

    /** 月度跨度上限（含首尾月）。 */
    public static final int MAX_MONTH_SPAN = 36;

    public static final int MIN_YEAR = 2000;
    public static final int MAX_YEAR = 2100;

    /** 业务时区（与 FR-STAT-07 一致）。 */
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private StatsPeriodParser() {
    }

    /**
     * 解析可选的 {@code YYYY-MM}（导出 {@code month} 参数）：空白返回 {@code null}，
     * 格式非法 → 5001。
     */
    public static YearMonth optionalMonth(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return YearMonth.parse(value.trim());
        } catch (DateTimeParseException ex) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID,
                    "month 必须为 YYYY-MM 格式");
        }
    }

    /**
     * 解析可选年份：空白默认当前年（Asia/Shanghai）；非法 → 5001，越界 → 5002。
     */
    public static int yearOrDefault(String value) {
        if (value == null || value.isBlank()) {
            return LocalDate.now(SHANGHAI).getYear();
        }
        return requireYear(value);
    }

    /**
     * 解析必填的 {@code YYYY-MM}；缺失/格式非法 → 5001。
     */
    public static YearMonth requireMonth(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID, field + " 必填");
        }
        String trimmed = value.trim();
        try {
            return YearMonth.parse(trimmed);
        } catch (DateTimeParseException ex) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID,
                    field + " 必须为 YYYY-MM 格式");
        }
    }

    /**
     * 校验区间：from ≤ to，且跨度不超过 {@value #MAX_MONTH_SPAN} 个月（含首尾）。
     */
    public static void requireRange(YearMonth from, YearMonth to) {
        if (from.isAfter(to)) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID, "from 不能晚于 to");
        }
        long months = java.time.temporal.ChronoUnit.MONTHS.between(from, to) + 1;
        if (months > MAX_MONTH_SPAN) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID,
                    "统计区间跨度不能超过 " + MAX_MONTH_SPAN + " 个月");
        }
    }

    /**
     * 解析必填年份：缺失/非数字 → 5001；不在 2000..2100 → 5002。
     */
    public static int requireYear(String value) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID, "year 必填");
        }
        int year;
        try {
            year = Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID,
                    "year 必须为 4 位数字");
        }
        if (year < MIN_YEAR || year > MAX_YEAR) {
            throw new BadRequestException(ErrorCode.STATS_YEAR_OUT_OF_RANGE,
                    "year 必须在 " + MIN_YEAR + ".." + MAX_YEAR + " 之间");
        }
        return year;
    }
}