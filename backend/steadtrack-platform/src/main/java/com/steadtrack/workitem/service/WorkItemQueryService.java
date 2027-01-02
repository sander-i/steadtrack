// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectRow;
import com.steadtrack.project.domain.ProjectStatus;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.workitem.domain.ActivityRow;
import com.steadtrack.workitem.domain.ExternalLink;
import com.steadtrack.workitem.domain.FacetCountRow;
import com.steadtrack.workitem.domain.IterationRefRow;
import com.steadtrack.workitem.domain.MyWorkQuery;
import com.steadtrack.workitem.domain.MyWorkSummaryRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemChainRow;
import com.steadtrack.workitem.domain.WorkItemEventViewRow;
import com.steadtrack.workitem.domain.WorkItemQuery;
import com.steadtrack.workitem.domain.WorkItemViewRow;
import com.steadtrack.workitem.dto.ActivityResponse;
import com.steadtrack.workitem.dto.ExternalLinkResponse;
import com.steadtrack.workitem.dto.FacetValue;
import com.steadtrack.workitem.dto.IterationRefResponse;
import com.steadtrack.workitem.dto.MyWorkSummaryResponse;
import com.steadtrack.workitem.dto.ParentChainNode;
import com.steadtrack.workitem.dto.SearchProjectItem;
import com.steadtrack.workitem.dto.SearchResponse;
import com.steadtrack.workitem.dto.WorkItemEventResponse;
import com.steadtrack.workitem.dto.WorkItemFacetsResponse;
import com.steadtrack.workitem.dto.WorkItemResponse;
import com.steadtrack.workitem.dto.WorkItemSummary;
import com.steadtrack.workitem.repository.ExternalLinkMapper;
import com.steadtrack.workitem.repository.WorkItemEventMapper;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 工作项查询（列表筛选/排序/分页、详情、事件分页）。
 *
 * <p>路径参数只有 {@code itemKey} 的接口无法用 {@code @PreAuthorize}，成员与权限
 * 判定集中在服务层（架构设计 §5.2.2「双保险」）。</p>
 */
@Service
public class WorkItemQueryService {

    /** itemKey 形如 {@code KEY-1}（KEY 2–10 位大写字母）；格式非法按 4001 处理。 */
    private static final Pattern ITEM_KEY_PATTERN = Pattern.compile("^[A-Z]{2,10}-[0-9]+$");

    private final WorkItemMapper workItemMapper;
    private final WorkItemEventMapper workItemEventMapper;
    private final ProjectMapper projectMapper;
    private final PermissionService permissionService;
    private final ExternalLinkMapper externalLinkMapper;
    private final ObjectMapper objectMapper;
    private final int maxDepth;

    public WorkItemQueryService(WorkItemMapper workItemMapper,
            WorkItemEventMapper workItemEventMapper,
            ProjectMapper projectMapper,
            PermissionService permissionService,
            ExternalLinkMapper externalLinkMapper,
            ObjectMapper objectMapper,
            @Value("${steadtrack.workitem.max-depth:5}") int maxDepth) {
        this.workItemMapper = workItemMapper;
        this.workItemEventMapper = workItemEventMapper;
        this.projectMapper = projectMapper;
        this.permissionService = permissionService;
        this.externalLinkMapper = externalLinkMapper;
        this.objectMapper = objectMapper;
        this.maxDepth = Math.max(1, maxDepth);
    }

    /**
     * 项目内工作项列表：组合筛选 + 排序 + 分页（只含未删除）。
     */
    public PageResult<WorkItemResponse> list(String projectKey, WorkItemQuery query) {
        Project project = requireProject(projectKey);
        query.setProjectId(project.getId());
        long total = workItemMapper.countSearch(query);
        List<WorkItemResponse> list = total == 0
                ? List.of()
                : toResponses(workItemMapper.search(query));
        return new PageResult<>(list, total, pageOf(query), query.getLimit());
    }

    private static int pageOf(WorkItemQuery query) {
        return query.getLimit() <= 0 ? 1 : (int) (query.getOffset() / query.getLimit()) + 1;
    }

    /**
     * 模块 / 标签候选（facets）：只统计项目内未删除工作项，与当前筛选、分页无关。
     *
     * <p>归档项目允许只读查询（不调用 {@link #requireActive}）；成员与 {@code VIEW}
     * 权限由 controller 的 {@code @PreAuthorize} 拦截，项目不存在仍返回 3001。</p>
     */
    public WorkItemFacetsResponse facets(String projectKey) {
        Project project = requireProject(projectKey);
        return new WorkItemFacetsResponse(
                toFacetValues(workItemMapper.moduleFacets(project.getId())),
                toFacetValues(workItemMapper.labelFacets(project.getId())));
    }

    private static List<FacetValue> toFacetValues(List<FacetCountRow> rows) {
        return rows.stream()
                .map(row -> new FacetValue(row.getValue(),
                        row.getItemCount() == null ? 0L : row.getItemCount()))
                .toList();
    }

    /**
     * 工作项自身及所有后代挂载的去重迭代（需求详情「关联迭代」区域）。
     */
    public List<IterationRefResponse> iterations(String itemKey) {
        ItemContext context = requireContext(itemKey);
        requireMember(context.project());
        requirePermission(context.project(), ProjectPermission.VIEW);
        if (context.item().getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        return workItemMapper.findMountedIterationsInSubtree(context.item().getId()).stream()
                .map(WorkItemQueryService::toIterationRef)
                .toList();
    }

    private static IterationRefResponse toIterationRef(IterationRefRow row) {
        return new IterationRefResponse(row.getId(), row.getName(), row.getStatus(),
                row.getBaseBranch());
    }

    /**
     * 按编号查详情：非成员 3010；已删除项仅具备 DELETE_ITEM 者可读（用于恢复），
     * 其他成员 4002。
     */
    public WorkItemResponse get(String itemKey) {
        ItemContext context = requireContext(itemKey);
        requireMember(context.project());
        requirePermission(context.project(), ProjectPermission.VIEW);
        if (context.item().getDeletedAt() != null
                && !permissionService.has(context.project().getKey(),
                        ProjectPermission.DELETE_ITEM)) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        return toResponse(context.item().getId());
    }

    /**
     * 工作项外部链接列表（STEADTRACK-33）。
     *
     * <p>权限与 404 语义与详情查询保持一致：非成员 3010；缺 VIEW 3011；不存在/格式
     * 非法 4001；已删除工作项仅具备 DELETE_ITEM 者可读，否则 4002。响应不含 Token
     * 或内部错误信息，标题始终非空。</p>
     */
    public List<ExternalLinkResponse> externalLinks(String itemKey) {
        ItemContext context = requireContext(itemKey);
        requireMember(context.project());
        requirePermission(context.project(), ProjectPermission.VIEW);
        if (context.item().getDeletedAt() != null
                && !permissionService.has(context.project().getKey(),
                        ProjectPermission.DELETE_ITEM)) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        List<ExternalLink> links = externalLinkMapper.findByItemId(context.item().getId());
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        List<ExternalLinkResponse> result = new ArrayList<>(links.size());
        for (ExternalLink link : links) {
            result.add(toExternalLinkResponse(link));
        }
        return result;
    }

    private ExternalLinkResponse toExternalLinkResponse(ExternalLink link) {
        JsonNode metadata = parseMetadata(link.getMetadata());
        String title = firstNonBlank(link.getTitle(),
                metadataText(metadata, "anchorText"),
                titleFromUrl(link.getUrl()),
                DocmostLinkExtractor.DEFAULT_TITLE);
        return new ExternalLinkResponse(
                link.getId() == null ? 0L : link.getId(),
                link.getSystem(),
                link.getLinkType(),
                link.getExternalId(),
                title,
                link.getUrl(),
                metadataText(metadata, "source"),
                metadataText(metadata, "resolveStatus"));
    }

    private JsonNode parseMetadata(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String metadataText(JsonNode metadata, String field) {
        if (metadata == null || !metadata.isObject()) {
            return null;
        }
        JsonNode value = metadata.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String text = value.asText();
        return text == null || text.isBlank() ? null : text;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return DocmostLinkExtractor.DEFAULT_TITLE;
    }

    private static String titleFromUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String withoutQuery = url;
        int query = withoutQuery.indexOf('?');
        if (query >= 0) {
            withoutQuery = withoutQuery.substring(0, query);
        }
        int fragment = withoutQuery.indexOf('#');
        if (fragment >= 0) {
            withoutQuery = withoutQuery.substring(0, fragment);
        }
        int scheme = withoutQuery.indexOf("://");
        int pathStart = scheme >= 0 ? withoutQuery.indexOf('/', scheme + 3) : -1;
        if (pathStart < 0 || pathStart >= withoutQuery.length() - 1) {
            return null;
        }
        String path = withoutQuery.substring(pathStart);
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        int slash = path.lastIndexOf('/');
        String segment = slash >= 0 ? path.substring(slash + 1) : path;
        if (segment.isBlank()) {
            return null;
        }
        try {
            String decoded = URLDecoder.decode(segment.replace("+", "%2B"),
                    StandardCharsets.UTF_8);
            if (!decoded.isBlank()) {
                segment = decoded;
            }
        } catch (IllegalArgumentException ignored) {
            // 保留原文
        }
        String cleaned = segment.replaceAll("[\\p{Cntrl}]+", " ").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        return DocmostLinkExtractor.truncate(cleaned,
                DocmostLinkExtractor.MAX_TITLE_LENGTH);
    }

    /**
     * 事件分页（at DESC, id DESC）；已删除工作项的历史仍可查。
     */
    public PageResult<WorkItemEventResponse> events(String itemKey, int page, int size) {
        ItemContext context = requireContext(itemKey);
        requireMember(context.project());
        requirePermission(context.project(), ProjectPermission.VIEW);
        long itemId = context.item().getId();
        long total = workItemEventMapper.countByItemId(itemId);
        List<WorkItemEventResponse> list = total == 0
                ? List.of()
                : workItemEventMapper.pageByItemId(itemId, size, (long) (page - 1) * size)
                        .stream().map(WorkItemQueryService::toResponse).toList();
        return new PageResult<>(list, total, page, size);
    }

    /**
     * 按 ID 回读完整详情（JOIN 项目/状态/人员/聚合），并填充父链。
     */
    public WorkItemResponse toResponse(long itemId) {
        WorkItemViewRow row = workItemMapper.findViewById(itemId);
        if (row == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        Map<Long, WorkItemChainRow> nodes = loadAncestors(List.of(row));
        return toResponse(row, chainOf(row.getParentId(), nodes));
    }

    /**
     * 解析 itemKey → 项目 + 工作项（包含已软删行）。
     *
     * @throws NotFoundException 4001：格式非法、工作项不存在、项目不存在
     */
    public ItemContext requireContext(String itemKey) {
        if (itemKey == null || !ITEM_KEY_PATTERN.matcher(itemKey).matches()) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        WorkItem item = workItemMapper.findByItemKey(itemKey);
        if (item == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        Project project = projectMapper.findByIdActive(item.getProjectId());
        if (project == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return new ItemContext(project, item);
    }

    /**
     * 项目不存在 → 3001。
     */
    public Project requireProject(String projectKey) {
        Project project = projectKey == null ? null : projectMapper.findByKey(projectKey);
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return project;
    }

    /**
     * 非项目成员 → 3010（系统管理员视为成员）。
     */
    public void requireMember(Project project) {
        if (!permissionService.isMember(project.getKey())) {
            throw new ForbiddenException(ErrorCode.NOT_PROJECT_MEMBER,
                    ErrorCode.NOT_PROJECT_MEMBER.message());
        }
    }

    /**
     * 项目角色不足 → 3011。
     */
    public void requirePermission(Project project, ProjectPermission permission) {
        if (!permissionService.has(project.getKey(), permission)) {
            throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                    ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
    }

    /**
     * 归档项目只读 → 3003。
     */
    public void requireActive(Project project) {
        if (project.isArchived() || ProjectStatus.ARCHIVED.name().equals(project.getStatus())) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    /**
     * 详情/列表行 → 响应（P4 新增 parent/child/commentCount 字段）。
     */
    public static WorkItemResponse toResponse(WorkItemViewRow row) {
        return toResponse(row, List.of());
    }

    /**
     * 详情/列表行 → 响应，附带父链（STEADTRACK-18，根 → 直接父）。
     */
    public static WorkItemResponse toResponse(WorkItemViewRow row,
            List<ParentChainNode> parentChain) {
        int childTotal = row.getChildTotal() == null ? 0 : row.getChildTotal();
        int childDone = row.getChildDone() == null ? 0 : row.getChildDone();
        int childPercent = childTotal == 0 ? 0
                : (int) Math.round(childDone * 100.0 / childTotal);
        int commentCount = row.getCommentCount() == null ? 0 : row.getCommentCount();
        return new WorkItemResponse(
                row.getId(),
                row.getItemKey(),
                row.getProjectKey(),
                row.getProjectName(),
                row.getSeq(),
                row.getType(),
                row.getTitle(),
                row.getDescription(),
                row.getStateId(),
                row.getStateName(),
                row.getStateCategory(),
                Boolean.TRUE.equals(row.getStateVerification()),
                row.getPriority(),
                row.getSeverity(),
                row.getAssigneeId(),
                row.getAssigneeName(),
                row.getAssigneeAvatarUrl(),
                row.getIterationId(),
                row.getIterationName(),
                row.getMilestoneId(),
                row.getMilestoneName(),
                row.getReporterId(),
                row.getReporterName(),
                row.getModule(),
                row.getLabels() == null ? new String[0] : row.getLabels(),
                row.getEstimateHours(),
                row.getStartDate(),
                row.getDueDate(),
                row.getAffectedScope(),
                row.getFixVersion(),
                row.getVersion() == null ? 0L : row.getVersion(),
                row.getClosedAt(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getDeletedAt(),
                row.getParentId(),
                row.getParentKey(),
                row.getParentTitle(),
                parentChain,
                childDone,
                childTotal,
                childPercent,
                commentCount,
                row.getWorklogHours() == null ? BigDecimal.ZERO : row.getWorklogHours());
    }

    /**
     * 列表/看板行 → 响应，批量填充父链（整页最多 {@code maxDepth} 次 IN 查询）。
     */
    public List<WorkItemResponse> toResponses(List<WorkItemViewRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<Long, WorkItemChainRow> nodes = loadAncestors(rows);
        List<WorkItemResponse> result = new ArrayList<>(rows.size());
        for (WorkItemViewRow row : rows) {
            result.add(toResponse(row, chainOf(row.getParentId(), nodes)));
        }
        return result;
    }

    /**
     * 逐层批量加载父链节点：从直接父开始，直到根或 maxDepth 层。
     */
    private Map<Long, WorkItemChainRow> loadAncestors(List<WorkItemViewRow> rows) {
        Map<Long, WorkItemChainRow> nodes = new HashMap<>();
        Set<Long> frontier = new LinkedHashSet<>();
        for (WorkItemViewRow row : rows) {
            if (row.getParentId() != null) {
                frontier.add(row.getParentId());
            }
        }
        int level = 0;
        while (!frontier.isEmpty() && level < maxDepth) {
            List<WorkItemChainRow> found = workItemMapper.findChainNodes(frontier);
            Set<Long> next = new LinkedHashSet<>();
            for (WorkItemChainRow node : found) {
                nodes.put(node.getId(), node);
                if (node.getParentId() != null && !nodes.containsKey(node.getParentId())) {
                    next.add(node.getParentId());
                }
            }
            frontier = next;
            level++;
        }
        return nodes;
    }

    /**
     * 从直接父沿链上溯，返回「根 → 直接父」；链中断（父项已删除/不存在）时停止。
     */
    private static List<ParentChainNode> chainOf(Long parentId, Map<Long, WorkItemChainRow> nodes) {
        if (parentId == null) {
            return List.of();
        }
        LinkedList<ParentChainNode> chain = new LinkedList<>();
        Set<Long> visited = new HashSet<>();
        Long cursor = parentId;
        while (cursor != null && visited.add(cursor)) {
            WorkItemChainRow node = nodes.get(cursor);
            if (node == null) {
                break;
            }
            chain.addFirst(new ParentChainNode(node.getItemKey(), node.getTitle(), node.getType()));
            cursor = node.getParentId();
        }
        return List.copyOf(chain);
    }

    /**
     * 跨项目「我的工作项」（M6 / 设计 §7.1、§7.2）。
     *
     * <p>只返回未删除、ACTIVE 项目中的工作项；非系统管理员限定为项目成员，
     * 系统管理员可查看所有项目（与项目列表的可视范围一致）。</p>
     */
    public PageResult<WorkItemResponse> myWork(SteadTrackPrincipal principal,
            MyWorkFilterParser.ListQuery parsed) {
        MyWorkQuery query = parsed.query();
        query.setUserId(principal.userId());
        query.setMemberUserId(principal.systemAdmin() ? null : principal.userId());
        long total = workItemMapper.countMyWork(query);
        List<WorkItemResponse> list = total == 0
                ? List.of()
                : toResponses(workItemMapper.searchMyWork(query));
        return new PageResult<>(list, total, parsed.page(), parsed.size());
    }

    /**
     * 工作台摘要：指派给我且未完成的待处理 / 逾期 / 今日到期。
     */
    public MyWorkSummaryResponse summary(SteadTrackPrincipal principal) {
        MyWorkSummaryRow row = workItemMapper.summary(
                principal.userId(),
                principal.systemAdmin() ? null : principal.userId(),
                LocalDate.now(WorkItemFilterParser.ZONE));
        if (row == null) {
            return new MyWorkSummaryResponse(0, 0, 0);
        }
        return new MyWorkSummaryResponse(
                row.getPending() == null ? 0 : row.getPending().intValue(),
                row.getOverdue() == null ? 0 : row.getOverdue().intValue(),
                row.getDueToday() == null ? 0 : row.getDueToday().intValue());
    }

    /**
     * 全局搜索（M6 / 设计 §8.1）：工作项（标题 / 编号）+ 项目（key / 名称）。
     *
     * <p>两组结果都只返回当前用户可见的数据；工作项限制为 ACTIVE 项目。</p>
     */
    public SearchResponse search(String keyword, int limit, SteadTrackPrincipal principal) {        if (keyword == null || keyword.isBlank()) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "q 不能为空");
        }
        String trimmed = keyword.trim();
        if (trimmed.length() > 100) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "q 不能超过 100 个字符");
        }
        Long memberUserId = principal.systemAdmin() ? null : principal.userId();

        MyWorkQuery itemQuery = new MyWorkQuery();
        itemQuery.setToday(LocalDate.now(WorkItemFilterParser.ZONE));
        itemQuery.setMemberUserId(memberUserId);
        itemQuery.setQ(WorkItemFilterParser.escapeLike(trimmed));
        itemQuery.setSortField("updatedAt");
        itemQuery.setSortDirection("desc");
        itemQuery.setLimit(limit);
        itemQuery.setOffset(0);
        List<WorkItemResponse> workItems = toResponses(workItemMapper.searchMyWork(itemQuery));

        List<ProjectRow> projectRows = projectMapper.search(
                ProjectStatus.ACTIVE.name(), memberUserId, trimmed,
                "updatedAt", "desc", limit, 0);
        List<SearchProjectItem> projects = projectRows.stream()
                .map(row -> new SearchProjectItem(row.getKey(), row.getName(), row.getStatus()))
                .toList();
        return new SearchResponse(workItems, projects);
    }

    /**
     * 项目动态：最近的工作项事件（项目概览右栏）。
     */
    public List<ActivityResponse> activity(String projectKey, int limit) {
        Project project = requireProject(projectKey);
        requireMember(project);
        return workItemEventMapper.listActivity(project.getId(), null, limit).stream()
                .map(WorkItemQueryService::toActivity).toList();
    }

    /**
     * 跨项目动态（工作台）：只返回当前用户可见项目；系统管理员不限。
     */
    public List<ActivityResponse> myActivity(int limit, SteadTrackPrincipal principal) {
        Long memberUserId = principal.systemAdmin() ? null : principal.userId();
        return workItemEventMapper.listActivity(null, memberUserId, limit).stream()
                .map(WorkItemQueryService::toActivity).toList();
    }

    private static ActivityResponse toActivity(ActivityRow row) {
        return new ActivityResponse(
                row.getId(),
                row.getItemKey(),
                row.getItemTitle(),
                row.getProjectKey(),
                row.getProjectName(),
                row.getField(),
                row.getOldValue(),
                row.getNewValue(),
                row.getActorId(),
                row.getActorName(),
                row.getAt());
    }

    /**
     * 查询行 → 子项摘要（父子关系接口用），附带该子项自身子树的完成进度。
     */
    public static WorkItemSummary toSummary(WorkItemViewRow row) {
        int childTotal = row.getChildTotal() == null ? 0 : row.getChildTotal();
        int childDone = row.getChildDone() == null ? 0 : row.getChildDone();
        int childPercent = childTotal == 0 ? 0
                : (int) Math.round(childDone * 100.0 / childTotal);
        return new WorkItemSummary(
                row.getId(),
                row.getItemKey(),
                row.getProjectKey(),
                row.getType(),
                row.getTitle(),
                row.getStateId(),
                row.getStateName(),
                row.getStateCategory(),
                row.getPriority(),
                row.getSeverity(),
                row.getAssigneeId(),
                row.getAssigneeName(),
                row.getAssigneeAvatarUrl(),
                row.getReporterId(),
                row.getReporterName(),
                row.getDueDate(),
                row.getVersion() == null ? 0L : row.getVersion(),
                childDone,
                childTotal,
                childPercent);
    }

    private static WorkItemEventResponse toResponse(WorkItemEventViewRow row) {
        return new WorkItemEventResponse(
                row.getId(),
                row.getField(),
                row.getOldValue(),
                row.getNewValue(),
                row.getActorId(),
                row.getActorName(),
                row.getAt());
    }

    /**
     * itemKey 解析结果：项目（权限/归档判定）与工作项（含软删状态）。
     */
    public record ItemContext(Project project, WorkItem item) {
    }
}