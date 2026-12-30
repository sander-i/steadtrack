// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.metrics.SteadTrackMetrics;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.stats.config.StatsProperties;
import com.steadtrack.stats.controller.StatsExportParams;
import com.steadtrack.stats.dto.MonthStats;
import com.steadtrack.stats.dto.MonthlyStatsResponse;
import com.steadtrack.stats.repository.StatsQueryRepository;
import com.steadtrack.stats.service.StatsAccessService.StatsScope;
import com.steadtrack.stats.service.StatsQueryService.AnnualExport;
import com.steadtrack.stats.service.StatsQueryService.AnnualExportRow;
import com.steadtrack.workitem.domain.WorkItemQuery;
import com.steadtrack.workitem.domain.WorkItemViewRow;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.service.WorkItemFilterParser;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.apache.ibatis.cursor.Cursor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * CSV 导出（FR-EXPORT-01，架构设计 §6.10）。
 *
 * <p>约定：</p>
 * <ul>
 *   <li>先完成鉴权、参数校验、行数统计，全部通过后才写响应头与 BOM；
 *       因此参数/权限/0 行/超限错误仍返回统一 JSON 信封；</li>
 *   <li>月度/年度数据量固定（12/1 行、5 行），工作项列表用 MyBatis
 *       {@link Cursor} + PostgreSQL 服务端游标流式写出，不把全量行载入内存；</li>
 *   <li>口径说明行以 {@code #} 开头，供前端与 Excel 校验。</li>
 * </ul>
 */
@Service
public class StatsExportService {

    /** 月度 CSV 表头。 */
    public static final List<String> MONTHLY_HEADER = List.of(
            "月份", "新增数", "完成-需求", "完成-Bug", "完成-任务", "完成次数合计",
            "去重完成数", "期初未完成", "完成率", "重开次数", "取消次数",
            "平均周期(小时)", "中位周期(小时)", "逾期数");

    /** 年度 CSV 表头。 */
    public static final List<String> ANNUAL_HEADER = List.of(
            "年份", "新增数", "完成-需求", "完成-Bug", "完成-任务", "完成次数合计",
            "去重完成数", "完成率");

    /** 工作项 CSV 表头。 */
    public static final List<String> ITEMS_HEADER = List.of(
            "编号", "标题", "类型", "状态", "优先级", "严重程度", "负责人", "报告人",
            "模块", "标签", "开始日期", "截止日期", "预估工时", "创建时间", "更新时间",
            "关闭时间");

    static final String TYPE_MONTHLY = "monthly";
    static final String TYPE_ANNUAL = "annual";
    static final String TYPE_ITEMS = "items";
    static final String TYPE_INVALID = "invalid";

    private static final String CSV_CONTENT_TYPE = "text/csv; charset=UTF-8";
    private static final int FLUSH_EVERY_ROWS = 200;
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String ALL_PROJECTS_LABEL = "全部项目";

    private final StatsQueryService queryService;
    private final StatsAccessService accessService;
    private final StatsQueryRepository queryRepository;
    private final WorkItemMapper workItemMapper;
    private final StatsProperties properties;
    private final SteadTrackMetrics metrics;

    public StatsExportService(StatsQueryService queryService, StatsAccessService accessService,
            StatsQueryRepository queryRepository, WorkItemMapper workItemMapper,
            StatsProperties properties, SteadTrackMetrics metrics) {
        this.queryService = queryService;
        this.accessService = accessService;
        this.queryRepository = queryRepository;
        this.workItemMapper = workItemMapper;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * 导出入口：按 {@code type} 分派；所有校验失败在写响应前抛出。
     */
    @Transactional(readOnly = true)
    public void export(StatsExportParams params, HttpServletResponse response,
            SteadTrackPrincipal principal) {
        String type = normalizeType(params.exportType());
        Timer.Sample sample = metrics.startTimer();
        boolean success = false;
        try {
            switch (type) {
                case TYPE_MONTHLY -> exportMonthly(params, response, principal);
                case TYPE_ANNUAL -> exportAnnual(params, response, principal);
                case TYPE_ITEMS -> exportItems(params, response, principal);
                default -> throw unsupportedType();
            }
            success = true;
        } finally {
            metrics.recordExport(sample, type, success);
        }
    }

    // ------------------------------------------------------------------
    // 月度 / 年度
    // ------------------------------------------------------------------

    private void exportMonthly(StatsExportParams params, HttpServletResponse response,
            SteadTrackPrincipal principal) {
        YearMonth month = StatsPeriodParser.optionalMonth(params.getMonth());
        YearMonth from;
        YearMonth to;
        int year;
        if (month != null) {
            if (params.getYear() != null && !params.getYear().isBlank()) {
                int explicitYear = StatsPeriodParser.requireYear(params.getYear());
                if (explicitYear != month.getYear()) {
                    throw new BadRequestException(ErrorCode.STATS_RANGE_INVALID,
                            "month 与 year 不一致");
                }
            }
            from = month;
            to = month;
            year = month.getYear();
        } else {
            year = StatsPeriodParser.yearOrDefault(params.getYear());
            from = YearMonth.of(year, 1);
            to = YearMonth.of(year, 12);
        }

        // 先按 EXPORT 能力校验（指定项目四种角色均有；非成员 3010）。
        accessService.resolveExport(params.getProject(), principal);
        MonthlyStatsResponse data = queryService.monthly(params.getProject(), from.toString(),
                to.toString(), principal);

        List<String> comments = List.of(
                "导出类型：月度报表",
                "项目：" + projectLabel(data.projectKey()),
                "统计年份：" + year,
                "统计范围：" + from + " 至 " + to,
                "calcVersion: " + data.calcVersion(),
                "完成次数口径：按工作项进入 done 类别的时间归属月份，重开后再完成会重复计数",
                "完成率口径：去重完成数 /（期初未完成 + 当期新增），上限 100%",
                "周期口径：创建至最终完成的小时数；平均周期按完成次数加权，"
                        + "中位周期取当月最终完成项的中位数",
                "逾期口径：未完成且截止日期早于统计日；月度列取当月每日日终逾期数之和");

        try {
            Writer writer = beginCsv(response,
                    CsvUtils.fileName(TYPE_MONTHLY, data.projectKey(), today()), comments,
                    MONTHLY_HEADER);
            for (MonthStats monthStats : data.months()) {
                writer.write(CsvUtils.row(monthlyRow(monthStats)));
            }
            writer.flush();
        } catch (IOException ex) {
            throw new IllegalStateException("写入月度 CSV 失败", ex);
        }
    }

    private void exportAnnual(StatsExportParams params, HttpServletResponse response,
            SteadTrackPrincipal principal) {
        AnnualExport data = queryService.annualForExport(params.getProject(), params.getYear(),
                principal);
        int firstYear = data.year() - data.years().size() + 1;

        List<String> comments = List.of(
                "导出类型：年度报表",
                "项目：" + projectLabel(data.projectKey()),
                "统计年份：" + data.year(),
                "统计范围：" + firstYear + " 至 " + data.year(),
                "calcVersion: " + data.calcVersion(),
                "完成次数口径：按工作项进入 done 类别的时间归属年份，重开后再完成会重复计数",
                "完成率口径：去重完成数 /（上年末未完成 + 当年新增），上限 100%",
                "周期口径：创建至最终完成的小时数；年度接口不展示周期明细",
                "逾期口径：未完成且截止日期早于统计日；年度报表展示完成与新增汇总");

        try {
            Writer writer = beginCsv(response,
                    CsvUtils.fileName(TYPE_ANNUAL, data.projectKey(), today()), comments,
                    ANNUAL_HEADER);
            for (AnnualExportRow row : data.years()) {
                writer.write(CsvUtils.row(annualRow(row)));
            }
            writer.flush();
        } catch (IOException ex) {
            throw new IllegalStateException("写入年度 CSV 失败", ex);
        }
    }

    // ------------------------------------------------------------------
    // 工作项（流式）
    // ------------------------------------------------------------------

    private void exportItems(StatsExportParams params, HttpServletResponse response,
            SteadTrackPrincipal principal) {
        String projectKey = params.getProject();
        if (projectKey == null || projectKey.isBlank()) {
            throw new BadRequestException(ErrorCode.STATS_PROJECT_REQUIRED,
                    "items 导出必须指定 project");
        }
        StatsScope scope = accessService.resolveExport(projectKey, principal);
        WorkItemQuery query = WorkItemFilterParser.parseList(params.toItemFilterMap()).filter();
        query.setProjectId(scope.projects().get(0).id());

        long total = workItemMapper.countSearch(query);
        checkExportable(total, properties.getMaxExportRows());

        int calcVersion = queryRepository.currentCalcVersion();
        List<String> comments = List.of(
                "导出类型：工作项列表",
                "项目：" + projectLabel(scope.projectKey()),
                "统计范围：截至 " + today() + "（Asia/Shanghai），仅含未删除工作项",
                "calcVersion: " + calcVersion,
                "筛选与排序：复用工作项列表参数；默认按更新时间倒序",
                "完成次数口径：按工作项进入 done 类别的时间统计，重开后再完成会重复计数",
                "完成率口径：去重完成数 /（期初未完成 + 当期新增），上限 100%",
                "周期口径：创建至最终完成的小时数",
                "逾期口径：未完成且截止日期早于统计日");

        try {
            Writer writer = beginCsv(response,
                    CsvUtils.fileName(TYPE_ITEMS, scope.projectKey(), today()), comments,
                    ITEMS_HEADER);
            try (Cursor<WorkItemViewRow> cursor = workItemMapper.cursorSearch(query)) {
                int count = 0;
                for (WorkItemViewRow row : cursor) {
                    writer.write(CsvUtils.row(itemRow(row)));
                    if (++count % FLUSH_EVERY_ROWS == 0) {
                        writer.flush();
                    }
                }
            }
            writer.flush();
        } catch (IOException ex) {
            throw new IllegalStateException("写入工作项 CSV 失败", ex);
        }
    }

    // ------------------------------------------------------------------
    // 校验 / 行组装 / 响应
    // ------------------------------------------------------------------

    /**
     * 导出类型归一化；非法值统一 tag 为 {@code invalid}（避免高基数指标标签）。
     */
    static String normalizeType(String raw) {
        if (raw == null) {
            return TYPE_INVALID;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            case TYPE_MONTHLY, TYPE_ANNUAL, TYPE_ITEMS -> value;
            default -> TYPE_INVALID;
        };
    }

    /**
     * 工作项导出行数校验：0 行 → 5010，超过上限 → 5011。
     */
    static void checkExportable(long total, int maxRows) {
        if (total <= 0) {
            throw new BadRequestException(ErrorCode.EXPORT_NO_DATA,
                    ErrorCode.EXPORT_NO_DATA.message());
        }
        if (total > maxRows) {
            throw new BadRequestException(ErrorCode.EXPORT_LIMIT_EXCEEDED,
                    "导出超过上限 " + maxRows + " 行，请缩小范围");
        }
    }

    private static BadRequestException unsupportedType() {
        return new BadRequestException(ErrorCode.EXPORT_TYPE_UNSUPPORTED,
                "type 只允许 monthly/annual/items");
    }

    private static Writer beginCsv(HttpServletResponse response, String fileName,
            List<String> comments, List<String> header) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(CSV_CONTENT_TYPE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                CsvUtils.contentDisposition(fileName));
        Writer writer = new BufferedWriter(
                new OutputStreamWriter(response.getOutputStream(), StandardCharsets.UTF_8));
        writer.write(CsvUtils.BOM);
        for (String comment : comments) {
            writer.write(CsvUtils.comment(comment));
        }
        writer.write(CsvUtils.row(header));
        return writer;
    }

    private static List<String> monthlyRow(MonthStats stats) {
        List<String> values = new ArrayList<>(MONTHLY_HEADER.size());
        values.add(stats.month());
        values.add(Integer.toString(stats.newCnt()));
        values.add(typeCount(stats.byType(), "REQUIREMENT"));
        values.add(typeCount(stats.byType(), "BUG"));
        values.add(typeCount(stats.byType(), "TASK"));
        values.add(Integer.toString(stats.doneCnt()));
        values.add(Integer.toString(stats.doneItemCnt()));
        values.add(Integer.toString(stats.openingCnt()));
        values.add(decimal(stats.doneRate()));
        values.add(Integer.toString(stats.reopenCnt()));
        values.add(Integer.toString(stats.canceledCnt()));
        values.add(decimal(stats.avgCycleHours()));
        values.add(decimal(stats.medianCycleHours()));
        values.add(Integer.toString(stats.overdueCnt()));
        return values;
    }

    private static List<String> annualRow(AnnualExportRow stats) {
        List<String> values = new ArrayList<>(ANNUAL_HEADER.size());
        values.add(Integer.toString(stats.year()));
        values.add(Integer.toString(stats.newCnt()));
        values.add(typeCount(stats.doneByType(), "REQUIREMENT"));
        values.add(typeCount(stats.doneByType(), "BUG"));
        values.add(typeCount(stats.doneByType(), "TASK"));
        values.add(Integer.toString(stats.doneCnt()));
        values.add(Long.toString(stats.doneItemCnt()));
        values.add(decimal(stats.doneRate()));
        return values;
    }

    private static List<String> itemRow(WorkItemViewRow row) {
        return List.of(
                nullToEmpty(row.getItemKey()),
                nullToEmpty(row.getTitle()),
                nullToEmpty(row.getType()),
                nullToEmpty(row.getStateName()),
                nullToEmpty(row.getPriority()),
                nullToEmpty(row.getSeverity()),
                nullToEmpty(row.getAssigneeName()),
                nullToEmpty(row.getReporterName()),
                nullToEmpty(row.getModule()),
                labels(row.getLabels()),
                row.getStartDate() == null ? "" : row.getStartDate().toString(),
                row.getDueDate() == null ? "" : row.getDueDate().toString(),
                row.getEstimateHours() == null ? "" : row.getEstimateHours().toPlainString(),
                timestamp(row.getCreatedAt()),
                timestamp(row.getUpdatedAt()),
                timestamp(row.getClosedAt()));
    }

    private static String labels(String[] labels) {
        if (labels == null || labels.length == 0) {
            return "";
        }
        return Arrays.stream(labels).filter(Objects::nonNull)
                .collect(Collectors.joining(","));
    }

    private static String timestamp(OffsetDateTime value) {
        if (value == null) {
            return "";
        }
        return value.atZoneSameInstant(StatsAccessService.SHANGHAI)
                .toLocalDateTime().format(TIMESTAMP);
    }

    private static String decimal(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }

    private static String typeCount(java.util.Map<String, Integer> counts, String type) {
        Integer value = counts == null ? null : counts.get(type);
        return Integer.toString(value == null ? 0 : value);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String projectLabel(String projectKey) {
        return projectKey == null || projectKey.isBlank() ? ALL_PROJECTS_LABEL : projectKey;
    }

    private static LocalDate today() {
        return LocalDate.now(StatsAccessService.SHANGHAI);
    }
}