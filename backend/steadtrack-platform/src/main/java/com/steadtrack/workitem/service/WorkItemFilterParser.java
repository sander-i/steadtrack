// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.workitem.domain.WorkItemQuery;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.util.MultiValueMap;

/**
 * 工作项列表/看板查询参数解析（FR-ITEM-09 / FR-ITEM-10 / FR-BOARD）。
 *
 * <p>所有非法值统一 1001（400）；多值参数支持重复 key 与逗号分隔两种写法，
 * 去重后保持出现顺序。日期区间按 Asia/Shanghai 日界换算：
 * {@code createdFrom} 含端点（当天 00:00 起），{@code createdTo} 含端点
 * （次日 00:00 之前），{@code dueFrom/dueTo} 直接比较 {@code date} 列。</p>
 */
public final class WorkItemFilterParser {

    /** 业务时区（FR-STAT-07）。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public static final String SORT_UPDATED_AT = "updatedAt";
    public static final String SORT_CREATED_AT = "createdAt";
    public static final String SORT_PRIORITY = "priority";
    public static final String SORT_DUE_DATE = "dueDate";
    public static final String SORT_ITEM_KEY = "itemKey";
    public static final String SORT_STATE = "state";

    private static final Set<String> TYPES = Set.of("REQUIREMENT", "BUG", "TASK");
    private static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2", "P3");
    private static final Set<String> LIST_SORTS = Set.of(
            SORT_UPDATED_AT, SORT_CREATED_AT, SORT_PRIORITY, SORT_DUE_DATE,
            SORT_ITEM_KEY, SORT_STATE);
    private static final Set<String> BOARD_SORTS = Set.of(
            SORT_UPDATED_AT, SORT_PRIORITY, SORT_DUE_DATE);
    private static final Set<String> SWIMLANES = Set.of("none", "assignee", "module");
    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private WorkItemFilterParser() {
    }

    /**
     * 解析列表查询：筛选 + 排序 + 分页。
     */
    public static ListQuery parseList(MultiValueMap<String, String> params) {
        WorkItemQuery query = parseCommon(params);
        query.setStateIds(parseIds(multi(params, "state"), "state"));

        Sort sort = parseSort(first(params, "sort"), LIST_SORTS);
        query.setSortField(sort.field());
        query.setSortDirection(sort.direction());

        int page = parsePage(params);
        int size = parseSize(params);
        query.setLimit(size);
        query.setOffset((long) (page - 1) * size);
        return new ListQuery(query, page, size);
    }

    /**
     * 解析看板查询：筛选 + 泳道 + 列内排序（状态列由服务端按状态配置决定）。
     */
    public static BoardQuery parseBoard(MultiValueMap<String, String> params) {
        WorkItemQuery query = parseCommon(params);
        query.setStateIds(parseIds(multi(params, "state"), "state"));
        Sort sort = parseSort(first(params, "sort"), BOARD_SORTS);
        query.setSortField(sort.field());
        query.setSortDirection(sort.direction());
        query.setLimit(Integer.MAX_VALUE);
        query.setOffset(0);

        String swimlane = first(params, "swimlane");
        if (swimlane == null || swimlane.isBlank()) {
            swimlane = "none";
        } else {
            swimlane = swimlane.trim().toLowerCase(Locale.ROOT);
        }
        if (!SWIMLANES.contains(swimlane)) {
            throw invalid("swimlane 只允许 none/assignee/module");
        }
        return new BoardQuery(query, swimlane);
    }

    private static WorkItemQuery parseCommon(MultiValueMap<String, String> params) {
        WorkItemQuery query = new WorkItemQuery();
        query.setToday(LocalDate.now(ZONE));

        query.setTypes(multi(params, "type"));
        for (String type : query.getTypes()) {
            if (!TYPES.contains(type)) {
                throw invalid("type 只允许 REQUIREMENT/BUG/TASK");
            }
        }

        List<String> assigneeRaw = multi(params, "assignee");
        boolean assigneeNone = false;
        LinkedHashSet<String> assigneeIdsRaw = new LinkedHashSet<>();
        for (String value : assigneeRaw) {
            if ("none".equals(value)) {
                assigneeNone = true;
            } else {
                assigneeIdsRaw.add(value);
            }
        }
        query.setAssigneeNone(assigneeNone);
        query.setAssigneeIds(parseIds(assigneeIdsRaw, "assignee"));

        // 迭代/里程碑与 assignee 完全一致的解析：none 字面量 + 正整数 ID 列表（OR）。
        List<String> iterationRaw = multi(params, "iteration");
        boolean iterationNone = false;
        LinkedHashSet<String> iterationIdsRaw = new LinkedHashSet<>();
        for (String value : iterationRaw) {
            if ("none".equals(value)) {
                iterationNone = true;
            } else {
                iterationIdsRaw.add(value);
            }
        }
        query.setIterationNone(iterationNone);
        query.setIterationIds(parseIds(iterationIdsRaw, "iteration"));

        List<String> milestoneRaw = multi(params, "milestone");
        boolean milestoneNone = false;
        LinkedHashSet<String> milestoneIdsRaw = new LinkedHashSet<>();
        for (String value : milestoneRaw) {
            if ("none".equals(value)) {
                milestoneNone = true;
            } else {
                milestoneIdsRaw.add(value);
            }
        }
        query.setMilestoneNone(milestoneNone);
        query.setMilestoneIds(parseIds(milestoneIdsRaw, "milestone"));

        List<String> moduleRaw = multi(params, "module");
        boolean moduleNone = false;
        LinkedHashSet<String> modules = new LinkedHashSet<>();
        for (String value : moduleRaw) {
            if ("none".equals(value)) {
                moduleNone = true;
            } else {
                modules.add(value);
            }
        }
        query.setModuleNone(moduleNone);
        query.setModules(List.copyOf(modules));

        query.setPriorities(multi(params, "priority"));
        for (String priority : query.getPriorities()) {
            if (!PRIORITIES.contains(priority)) {
                throw invalid("priority 只允许 P0/P1/P2/P3");
            }
        }

        query.setLabels(multi(params, "label"));

        String keyword = first(params, "q");
        query.setQ(keyword == null || keyword.isBlank() ? null : escapeLike(keyword.trim()));

        LocalDate createdFrom = parseDate(first(params, "createdFrom"), "createdFrom");
        LocalDate createdTo = parseDate(first(params, "createdTo"), "createdTo");
        query.setCreatedFrom(createdFrom == null ? null
                : createdFrom.atStartOfDay(ZONE).toOffsetDateTime());
        query.setCreatedToExclusive(createdTo == null ? null
                : createdTo.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());

        query.setDueFrom(parseDate(first(params, "dueFrom"), "dueFrom"));
        query.setDueTo(parseDate(first(params, "dueTo"), "dueTo"));

        String overdue = first(params, "overdue");
        if (overdue != null && !overdue.isBlank()) {
            String normalized = overdue.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(normalized)) {
                query.setOverdue(Boolean.TRUE);
            } else if ("false".equals(normalized)) {
                query.setOverdue(Boolean.FALSE);
            } else {
                throw invalid("overdue 只允许 true/false");
            }
        }

        String pendingVerification = first(params, "pendingVerification");
        if (pendingVerification != null && !pendingVerification.isBlank()) {
            String normalized = pendingVerification.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(normalized)) {
                query.setPendingVerification(Boolean.TRUE);
            } else if ("false".equals(normalized)) {
                query.setPendingVerification(Boolean.FALSE);
            } else {
                throw invalid("pendingVerification 只允许 true/false");
            }
        }
        return query;
    }

    /**
     * 重复 key 与逗号分隔都支持；空值丢弃，去重且保持顺序。
     */
    private static List<String> multi(MultiValueMap<String, String> params, String name) {
        List<String> values = params.get(name);
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            for (String part : value.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return List.copyOf(result);
    }

    private static List<Long> parseIds(Iterable<String> raw, String field) {
        LinkedHashSet<Long> result = new LinkedHashSet<>();
        for (String value : raw) {
            try {
                long id = Long.parseLong(value);
                if (id <= 0) {
                    throw new NumberFormatException("non-positive id");
                }
                result.add(id);
            } catch (NumberFormatException ex) {
                throw invalid(field + " 必须是正整数 ID");
            }
        }
        return List.copyOf(result);
    }

    private static Sort parseSort(String raw, Set<String> allowed) {
        if (raw == null || raw.isBlank()) {
            return new Sort(SORT_UPDATED_AT, "desc");
        }
        String[] parts = raw.trim().split(",", -1);
        if (parts.length > 2) {
            throw invalid("sort 格式为 <字段>[,asc|desc]");
        }
        String field = parts[0].trim();
        if (!allowed.contains(field)) {
            throw invalid("sort 字段只允许 " + String.join("/", allowed.stream().sorted().toList()));
        }
        String direction;
        if (parts.length == 2) {
            direction = parts[1].trim().toLowerCase(Locale.ROOT);
            if (!"asc".equals(direction) && !"desc".equals(direction)) {
                throw invalid("sort 方向只允许 asc/desc");
            }
        } else {
            direction = defaultDirection(field);
        }
        return new Sort(field, direction);
    }

    private static String defaultDirection(String field) {
        return switch (field) {
            case SORT_PRIORITY, SORT_DUE_DATE, SORT_ITEM_KEY, SORT_STATE -> "asc";
            default -> "desc";
        };
    }

    private static int parsePage(MultiValueMap<String, String> params) {
        String raw = first(params, "page");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PAGE;
        }
        try {
            int page = Integer.parseInt(raw.trim());
            if (page < 1) {
                throw new NumberFormatException("page < 1");
            }
            return page;
        } catch (NumberFormatException ex) {
            throw invalid("page 必须是不小于 1 的整数");
        }
    }

    private static int parseSize(MultiValueMap<String, String> params) {
        String raw = first(params, "size");
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SIZE;
        }
        try {
            int size = Integer.parseInt(raw.trim());
            if (size < 1 || size > MAX_SIZE) {
                throw new NumberFormatException("size out of range");
            }
            return size;
        } catch (NumberFormatException ex) {
            throw invalid("size 必须在 1–100 之间");
        }
    }

    private static LocalDate parseDate(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw invalid(field + " 必须是 ISO 日期（yyyy-MM-dd）");
        }
    }

    /**
     * 转义 ILIKE 通配符，避免用户输入的 % / _ 扩大匹配范围。
     */
    static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String first(MultiValueMap<String, String> params, String name) {
        List<String> values = params.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }

    private record Sort(String field, String direction) {
    }

    /**
     * 列表解析结果。
     */
    public record ListQuery(WorkItemQuery filter, int page, int size) {
    }

    /**
     * 看板解析结果。
     */
    public record BoardQuery(WorkItemQuery filter, String swimlane) {
    }
}