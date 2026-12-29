package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.steadtrack.common.web.BadRequestException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiCronSupportTest {

    @Test
    void normalizeCollapsesWhitespaceAndKeepsSixFields() {
        assertThat(AiCronSupport.normalize("  0   0\t2 * * *  ", false, null))
                .isEqualTo("0 0 2 * * *");
        assertThat(AiCronSupport.normalize("*/10 * * * * *", true, "0 0 2 * * *"))
                .isEqualTo("*/10 * * * * *");
    }

    @Test
    void normalizeUsesFallbackWhenRawNullAndDefaultWhenDisabledBlank() {
        assertThat(AiCronSupport.normalize(null, true, "15 30 1 * * *"))
                .isEqualTo("15 30 1 * * *");
        assertThat(AiCronSupport.normalize(null, false, null)).isEqualTo("0 0 2 * * *");
        assertThat(AiCronSupport.normalize("   ", false, "15 30 1 * * *"))
                .isEqualTo("0 0 2 * * *");
    }

    @Test
    void normalizeRejectsBlankExpressionWhenCronEnabled() {
        assertThatThrownBy(() -> AiCronSupport.normalize("  ", true, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("开启定时触发时 Cron 表达式不能为空");
        assertThatThrownBy(() -> AiCronSupport.normalize(null, true, " "))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("开启定时触发时 Cron 表达式不能为空");
    }

    @Test
    void normalizeRejectsFiveSevenAndMacroExpressions() {
        assertThatThrownBy(() -> AiCronSupport.normalize("0 2 * * *", false, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("必须为 6 段格式");
        assertThatThrownBy(() -> AiCronSupport.normalize("0 0 2 * * * *", false, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("必须为 6 段格式");
        assertThatThrownBy(() -> AiCronSupport.normalize("@daily", false, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("必须为 6 段格式");
    }

    @Test
    void normalizeRejectsInvalidRangesAndOverlongExpressions() {
        assertThatThrownBy(() -> AiCronSupport.normalize("0 0 25 * * *", false, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Cron 表达式非法");
        assertThatThrownBy(() -> AiCronSupport.normalize("0 61 * * * *", false, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Cron 表达式非法");

        String overlong = "0 0 2 1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,"
                + "25,26,27,28,29,30,31 * *";
        assertThat(overlong.length()).isGreaterThan(64);
        assertThatThrownBy(() -> AiCronSupport.normalize(overlong, false, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("不能超过 64 字符");
    }

    @Test
    void parseOrNullReturnsNullForInvalidOrNonSixFieldExpressions() {
        assertThat(AiCronSupport.parseOrNull(null)).isNull();
        assertThat(AiCronSupport.parseOrNull(" ")).isNull();
        assertThat(AiCronSupport.parseOrNull("0 2 * * *")).isNull();
        assertThat(AiCronSupport.parseOrNull("@daily")).isNull();
        assertThat(AiCronSupport.parseOrNull("0 0 25 * * *")).isNull();
        assertThat(AiCronSupport.parseOrNull("0 0 2 * * *")).isNotNull();
    }

    @Test
    void slotsBetweenInterpretsCronInAsiaShanghai() {
        // 每天 02:00:00 Asia/Shanghai = 前一天 18:00:00 UTC
        Instant slot = Instant.parse("2026-03-01T18:00:00Z");
        List<Instant> hits = AiCronSupport.slotsBetween("0 0 2 * * *",
                Instant.parse("2026-03-01T17:59:59Z"),
                Instant.parse("2026-03-01T18:00:01Z"), 10);
        assertThat(hits).containsExactly(slot);

        // 同一 UTC 时间若被当成 02:00 UTC（北京 10:00）则不应命中
        assertThat(AiCronSupport.slotsBetween("0 0 2 * * *",
                Instant.parse("2026-03-02T01:59:59Z"),
                Instant.parse("2026-03-02T02:00:01Z"), 10)).isEmpty();
    }

    @Test
    void slotsBetweenIncludesExactBoundariesAndRejectsInvalidBounds() {
        Instant slot = Instant.parse("2026-03-01T18:00:00Z");
        assertThat(AiCronSupport.slotsBetween("0 0 2 * * *", slot, slot, 10))
                .containsExactly(slot);
        assertThat(AiCronSupport.slotsBetween("0 0 2 * * *", slot.plusSeconds(1), slot, 10))
                .isEmpty();
        assertThat(AiCronSupport.slotsBetween("0 0 2 * * *", slot, slot, 0)).isEmpty();
        assertThat(AiCronSupport.slotsBetween("bad", slot, slot, 10)).isEmpty();
        assertThat(AiCronSupport.slotsBetween("0 0 2 * * *", null, slot, 10)).isEmpty();
    }

    @Test
    void slotsBetweenHandlesWeeklyMonthlyAndSecondStepsWithLimit() {
        // 每周一 09:30:00 Asia/Shanghai = 周一 01:30:00 UTC
        List<Instant> weekly = AiCronSupport.slotsBetween("0 30 9 * * 1",
                Instant.parse("2026-03-01T00:00:00Z"),
                Instant.parse("2026-03-08T00:00:00Z"), 10);
        assertThat(weekly).containsExactly(Instant.parse("2026-03-02T01:30:00Z"));

        // 每月 5 日 08:15:00 Asia/Shanghai = 5 日 00:15:00 UTC
        List<Instant> monthly = AiCronSupport.slotsBetween("0 15 8 5 * *",
                Instant.parse("2026-03-01T00:00:00Z"),
                Instant.parse("2026-04-01T00:00:00Z"), 10);
        assertThat(monthly).containsExactly(Instant.parse("2026-03-05T00:15:00Z"));

        // 每 10 秒；上界只到 25 秒，且 limit=1 只取第一个
        List<Instant> stepped = AiCronSupport.slotsBetween("*/10 * * * * *",
                Instant.parse("2026-03-01T10:00:01Z"),
                Instant.parse("2026-03-01T10:00:25Z"), 10);
        assertThat(stepped).containsExactly(
                Instant.parse("2026-03-01T10:00:10Z"),
                Instant.parse("2026-03-01T10:00:20Z"));
        assertThat(AiCronSupport.slotsBetween("*/10 * * * * *",
                Instant.parse("2026-03-01T10:00:01Z"),
                Instant.parse("2026-03-01T10:00:25Z"), 1))
                .containsExactly(Instant.parse("2026-03-01T10:00:10Z"));

        // 亚秒边界先截断到秒，仍应命中 10 秒槽位
        assertThat(AiCronSupport.slotsBetween("*/10 * * * * *",
                Instant.parse("2026-03-01T10:00:09.500Z"),
                Instant.parse("2026-03-01T10:00:10.100Z"), 10))
                .containsExactly(Instant.parse("2026-03-01T10:00:10Z"));
    }

    @Test
    void describeProducesReadableChineseText() {
        assertThat(AiCronSupport.describe("0 0 2 * * *")).isEqualTo("每天 02:00:00");
        assertThat(AiCronSupport.describe("30 15 9 * * 1")).isEqualTo("每周一 09:15:30");
        assertThat(AiCronSupport.describe("0 0 0 * * 0")).isEqualTo("每周日 00:00:00");
        assertThat(AiCronSupport.describe("0 0 8 5 * *")).isEqualTo("每月5日 08:00:00");
        assertThat(AiCronSupport.describe("* * * * * *")).isEqualTo("每秒");
        assertThat(AiCronSupport.describe("*/10 * * * * *")).isEqualTo("每 10 秒");
        assertThat(AiCronSupport.describe("0 0,30 9 * * *")).isEqualTo("Cron 0 0,30 9 * * *");
        assertThat(AiCronSupport.describe("")).isEmpty();
        assertThat(AiCronSupport.describe(null)).isEmpty();
        assertThat(AiCronSupport.describe("bad")).isEqualTo("无效 Cron");
        assertThat(AiCronSupport.describe("0 2 * * *")).isEqualTo("无效 Cron");
    }
}
