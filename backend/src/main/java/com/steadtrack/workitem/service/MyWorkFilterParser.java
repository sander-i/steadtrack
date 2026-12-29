// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.Paging;
import com.steadtrack.workitem.domain.MyWorkQuery;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.util.MultiValueMap;

/**
 * 「我的工作项」查询参数解析（M6 / 设计 §7.1、§7.2）。
 *
 * <p>跨项目接口不接受 projectId，只接受项目 key、状态类别、逾期/今日到期、
 * 关键字、排序与分页；非法值统一 1001。</p>
 */
public final class MyWorkFilterParser {

    private static final Set<String> CATEGORIES = Set.of("todo", "doing", "done", "canceled");
    private static final Set<String> SORTS = Set.of("updatedAt", "priority", "dueDate", "itemKey");
    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private MyWorkFilterParser() {
    }

    public record ListQuery(MyWorkQuery query, int page, int size) {
    }

    /**
     * 解析查询参数。{@code principalMemberId} 由调用方按系统管理员身份决定。
     */
    public static ListQuery parse(List<String> stateCategory, Boolean overdue, Boolean dueToday,
            String project, String q, String sort, Integer page, Integer size) {
        if (Boolean.TRUE.equals(overdue) && Boolean.TRUE.equals(dueToday)) {
            throw invalid("overdue 与 due 不能同时使用");
        }
        MyWorkQuery query = new MyWorkQuery();
        query.setToday(LocalDate.now(WorkItemFilterParser.ZONE));
        query.setStateCategories(parseCategories(stateCategory));
        query.setOverdue(Boolean.TRUE.equals(overdue));
        query.setDueToday(Boolean.TRUE.equals(dueToday));
        query.setProjectKey(project == null || project.isBlank()
                ? null : project.trim().toUpperCase(Locale.ROOT));
        query.setQ(q == null || q.isBlank() ? null : WorkItemFilterParser.escapeLike(q.trim()));

        Sort parsedSort = parseSort(sort);
        query.setSortField(parsedSort.field());
        query.setSortDirection(parsedSort.direction());

        int safePage = Paging.page(page == null ? DEFAULT_PAGE : page);
        int safeSize = Paging.size(size == null ? DEFAULT_SIZE : size, MAX_SIZE);
        query.setLimit(safeSize);
        query.setOffset((long) (safePage - 1) * safeSize);
        return new ListQuery(query, safePage, safeSize);
    }

    private static List<String> parseCategories(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String raw : values) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            for (String part : raw.split(",")) {
                String value = part.trim().toLowerCase(Locale.ROOT);
                if (value.isEmpty()) {
                    continue;
                }
                if (!CATEGORIES.contains(value)) {
                    throw invalid("stateCategory 只允许 todo/doing/done/canceled");
                }
                result.add(value);
            }
        }
        return List.copyOf(result);
    }

    private static Sort parseSort(String raw) {
        String field = "updatedAt";
        String direction = "desc";
        if (raw != null && !raw.isBlank()) {
            String[] parts = raw.trim().split(",", -1);
            if (parts.length > 2) {
                throw invalid("sort 格式应为 field,asc|desc");
            }
            field = parts[0].trim();
            if (parts.length == 2) {
                direction = parts[1].trim().toLowerCase(Locale.ROOT);
            }
            if (!SORTS.contains(field) || !("asc".equals(direction) || "desc".equals(direction))) {
                throw invalid("sort 只允许 updatedAt/priority/dueDate/itemKey + asc/desc");
            }
        }
        return new Sort(field, direction);
    }

    private record Sort(String field, String direction) {
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }

    /** 保留给将来从 MultiValueMap 直接解析的调用方（与列表接口一致的入参形态）。 */
    public static ListQuery parse(MultiValueMap<String, String> params) {
        List<String> categories = params.get("stateCategory");
        return parse(categories, firstBoolean(params, "overdue"), firstBoolean(params, "due"),
                first(params, "project"), first(params, "q"), first(params, "sort"),
                firstInt(params, "page"), firstInt(params, "size"));
    }

    private static String first(MultiValueMap<String, String> params, String name) {
        List<String> values = params.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static Boolean firstBoolean(MultiValueMap<String, String> params, String name) {
        String value = first(params, name);
        return value == null || value.isBlank() ? null : Boolean.valueOf(value);
    }

    private static Integer firstInt(MultiValueMap<String, String> params, String name) {
        String value = first(params, name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException ex) {
            throw invalid(name + " 必须是整数");
        }
    }
}
