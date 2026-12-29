// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels;
import com.steadtrack.common.web.BadRequestException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.scheduling.support.CronExpression;

/**
 * STEADTRACK-34 Cron 工具：严格 6 段（秒 分 时 日 月 周），时区固定 Asia/Shanghai。
 *
 * <p>Spring {@link CronExpression} 还支持 5 段与宏，所以解析前必须独立校验恰好 6 段。
 * 所有对外保存、调度匹配都经过本工具，保证校验与执行口径一致。</p>
 */
public final class AiCronSupport {

    public static final ZoneId ZONE = ZoneId.of(AiModels.DEFAULT_CRON_TIMEZONE);
    public static final int FIELD_COUNT = 6;

    private AiCronSupport() {
    }

    /**
     * 校验并归一化 Cron 表达式。
     *
     * @param raw         请求值；null 表示沿用 fallback
     * @param cronEnabled 定时触发是否开启；开启时空表达式非法
     * @param fallback    缺省表达式（通常为当前保存值或默认值）
     */
    public static String normalize(String raw, boolean cronEnabled, String fallback) {
        String candidate = raw == null ? fallback : raw.trim();
        if (candidate == null || candidate.isBlank()) {
            if (cronEnabled) {
                throw new BadRequestException("开启定时触发时 Cron 表达式不能为空");
            }
            candidate = AiModels.DEFAULT_CRON_EXPRESSION;
        }
        String normalized = candidate.trim().replaceAll("\\s+", " ");
        String[] fields = normalized.split(" ");
        if (fields.length != FIELD_COUNT) {
            throw new BadRequestException("Cron 表达式必须为 6 段格式（秒 分 时 日 月 周）");
        }
        try {
            CronExpression.parse(normalized);
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("Cron 表达式非法：" + ex.getMessage());
        }
        if (normalized.length() > 64) {
            throw new BadRequestException("Cron 表达式不能超过 64 字符");
        }
        return normalized;
    }

    /** 解析已保存的表达式；非法返回 null（调度器跳过，不中断其他项目）。 */
    public static CronExpression parseOrNull(String expression) {
        if (expression == null || expression.isBlank()) {
            return null;
        }
        String normalized = expression.trim().replaceAll("\\s+", " ");
        if (normalized.split(" ").length != FIELD_COUNT) {
            return null;
        }
        try {
            return CronExpression.parse(normalized);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /**
     * 枚举 [fromInclusive, toInclusive] 内的所有秒级触发点（按 Asia/Shanghai 解释）。
     * 最多返回 limit 个，防止异常表达式造成长循环。
     */
    public static List<Instant> slotsBetween(String expression, Instant fromInclusive,
            Instant toInclusive, int limit) {
        List<Instant> slots = new ArrayList<>();
        CronExpression cron = parseOrNull(expression);
        if (cron == null || fromInclusive == null || toInclusive == null
                || fromInclusive.isAfter(toInclusive) || limit <= 0) {
            return slots;
        }
        Instant from = fromInclusive.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant to = toInclusive.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // next() 是严格「之后」：游标回退 1 秒即可包含 from 本身。
        ZonedDateTime cursor = ZonedDateTime.ofInstant(from.minusSeconds(1), ZONE);
        while (slots.size() < limit) {
            ZonedDateTime next = cron.next(cursor);
            if (next == null) {
                break;
            }
            Instant slot = next.toInstant();
            if (slot.isAfter(to)) {
                break;
            }
            slots.add(slot);
            cursor = next;
        }
        return slots;
    }

    /** 简单中文可读说明（全局页项目触发频率一览使用）。 */
    public static String describe(String expression) {
        if (expression == null || expression.isBlank()) {
            return "";
        }
        String[] f = expression.trim().replaceAll("\\s+", " ").split(" ");
        if (f.length != FIELD_COUNT || parseOrNull(expression) == null) {
            return "无效 Cron";
        }
        String second = f[0];
        String minute = f[1];
        String hour = f[2];
        String day = f[3];
        String month = f[4];
        String dow = f[5];
        if (isNumber(second) && isNumber(minute) && isNumber(hour) && "*".equals(month)) {
            String time = String.format(Locale.ROOT, "%02d:%02d:%02d",
                    Integer.parseInt(hour), Integer.parseInt(minute), Integer.parseInt(second));
            if ("*".equals(day) && "*".equals(dow)) {
                return "每天 " + time;
            }
            if ("*".equals(day) && isNumber(dow)) {
                return "每周" + weekdayName(Integer.parseInt(dow)) + " " + time;
            }
            if (isNumber(day) && "*".equals(dow)) {
                return "每月" + Integer.parseInt(day) + "日 " + time;
            }
        }
        if ("*".equals(second) && "*".equals(minute) && "*".equals(hour)
                && "*".equals(day) && "*".equals(month) && "*".equals(dow)) {
            return "每秒";
        }
        if (second.startsWith("*/") && "*".equals(minute) && "*".equals(hour)
                && "*".equals(day) && "*".equals(month) && "*".equals(dow)) {
            return "每 " + second.substring(2) + " 秒";
        }
        return "Cron " + expression.trim();
    }

    private static boolean isNumber(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String weekdayName(int dow) {
        return switch (dow % 7) {
            case 0 -> "日";
            case 1 -> "一";
            case 2 -> "二";
            case 3 -> "三";
            case 4 -> "四";
            case 5 -> "五";
            case 6 -> "六";
            default -> String.valueOf(dow);
        };
    }
}

