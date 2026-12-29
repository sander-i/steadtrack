package com.steadtrack.stats.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CSV 转义、口径行、文件名与 Content-Disposition（FR-EXPORT-01 / RFC 4180）。
 */
class CsvUtilsTest {

    @Test
    void escapesCommaQuoteAndNewlines() {
        assertThat(CsvUtils.escape("a,b")).isEqualTo("\"a,b\"");
        assertThat(CsvUtils.escape("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(CsvUtils.escape("line1\nline2")).isEqualTo("\"line1\nline2\"");
        assertThat(CsvUtils.escape("line1\r\nline2")).isEqualTo("\"line1\r\nline2\"");
    }

    @Test
    void leavesPlainValuesAndNullEmpty() {
        assertThat(CsvUtils.escape(null)).isEmpty();
        assertThat(CsvUtils.escape("")).isEmpty();
        assertThat(CsvUtils.escape("plain 中文")).isEqualTo("plain 中文");
    }

    @Test
    void buildsRfc4180RowsWithCrlf() {
        String row = CsvUtils.row(Arrays.asList("x", null, "a,b", "q\"q"));
        assertThat(row).isEqualTo("x,,\"a,b\",\"q\"\"q\"\r\n");
    }

    @Test
    void commentAlwaysStartsWithHashAndStaysSingleLine() {
        assertThat(CsvUtils.comment("口径说明")).isEqualTo("# 口径说明\r\n");
        assertThat(CsvUtils.comment("a\nb")).isEqualTo("# a b\r\n");
        assertThat(CsvUtils.comment(null)).isEqualTo("# \r\n");
    }

    @Test
    void fileNameUsesProjectKeyOrDefaultAll() {
        LocalDate date = LocalDate.of(2026, 12, 7);
        assertThat(CsvUtils.fileName("monthly", "PAY", date))
                .isEqualTo("steadtrack-monthly-PAY-20261207.csv");
        assertThat(CsvUtils.fileName("annual", null, date))
                .isEqualTo("steadtrack-annual-ALL-20261207.csv");
        assertThat(CsvUtils.fileName("items", "  ", date))
                .isEqualTo("steadtrack-items-ALL-20261207.csv");
    }

    @Test
    void contentDispositionCarriesBothForms() {
        String value = CsvUtils.contentDisposition("steadtrack-items-PAY-20261207.csv");
        assertThat(value).startsWith(
                "attachment; filename=\"steadtrack-items-PAY-20261207.csv\"; filename*=UTF-8''");
        assertThat(value).contains("steadtrack-items-PAY-20261207.csv");
    }

    @Test
    void headerConstantsMatchContract() {
        assertThat(StatsExportService.MONTHLY_HEADER).containsExactly(
                "月份", "新增数", "完成-需求", "完成-Bug", "完成-任务", "完成次数合计",
                "去重完成数", "期初未完成", "完成率", "重开次数", "取消次数",
                "平均周期(小时)", "中位周期(小时)", "逾期数");
        assertThat(StatsExportService.ANNUAL_HEADER).containsExactly(
                "年份", "新增数", "完成-需求", "完成-Bug", "完成-任务", "完成次数合计",
                "去重完成数", "完成率");
        assertThat(StatsExportService.ITEMS_HEADER).containsExactly(
                "编号", "标题", "类型", "状态", "优先级", "严重程度", "负责人", "报告人",
                "模块", "标签", "开始日期", "截止日期", "预估工时", "创建时间", "更新时间",
                "关闭时间");
        assertThat(CsvUtils.row(StatsExportService.MONTHLY_HEADER).split(",")).hasSize(14);
    }

    @Test
    void rowOfHeaderValuesDoesNotNeedQuotes() {
        List<String> values = StatsExportService.ITEMS_HEADER;
        assertThat(CsvUtils.row(values)).doesNotContain("\"");
    }
}