// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemViewRow;
import com.steadtrack.workitem.dto.ChildrenResponse;
import com.steadtrack.workitem.dto.WorkItemSummary;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 父子关系（FR-ITEM-05 / STEADTRACK-18）：多级层级、子项查询与进度、挂载/解除、
 * PATCH parentId 校验。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>父项必须是 REQUIREMENT（4007），且必须同项目、未删除（4001）；</li>
 *   <li>REQUIREMENT 可以挂到 REQUIREMENT 下，构成多级树；子任务（TASK/BUG）
 *       可挂到任意层级的 REQUIREMENT；</li>
 *   <li>防循环：沿 parent_id 上溯遇到子项自身 → 4008；</li>
 *   <li>层级上限：整棵子树高度不超过 {@code steadtrack.workitem.max-depth}（默认 5，
 *       根为第 1 层），超出 → 4007，消息注明最大层数；</li>
 *   <li>单父项最多 50 个子项（4009）；</li>
 *   <li>子项改挂时覆盖原父项，写 {@code parent_id} 事件（old→new）；</li>
 *   <li>进度按整棵子树的叶子工作项聚合（见 {@code WorkItemSql}）。</li>
 * </ul>
 */
@Service
public class WorkItemParentService {

    private static final Logger log = LoggerFactory.getLogger(WorkItemParentService.class);

    private static final String TYPE_REQUIREMENT = "REQUIREMENT";
    private static final int MAX_CHILDREN = 50;
    private static final int MAX_ANCESTOR_WALK = 10_000;

    private final WorkItemMapper workItemMapper;
    private final WorkItemQueryService queryService;
    private final WorkItemEventService eventService;
    private final PermissionService permissionService;
    private final int maxDepth;

    public WorkItemParentService(WorkItemMapper workItemMapper,
            WorkItemQueryService queryService,
            WorkItemEventService eventService,
            PermissionService permissionService,
            @Value("${steadtrack.workitem.max-depth:5}") int maxDepth) {
        this.workItemMapper = workItemMapper;
        this.queryService = queryService;
        this.eventService = eventService;
        this.permissionService = permissionService;
        this.maxDepth = Math.max(1, maxDepth);
    }

    /**
     * 子项列表 + 进度（成员可读；已删子项不列出）。
     */
    public ChildrenResponse children(String itemKey) {
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        queryService.requireMember(context.project());
        queryService.requirePermission(context.project(), ProjectPermission.VIEW);
        if (context.item().getDeletedAt() != null
                && !permissionService.has(context.project().getKey(),
                        ProjectPermission.DELETE_ITEM)) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        return buildChildren(context.item());
    }

    /**
     * 挂载子项：父项 REQUIREMENT；子项同项目、未删除；防循环；层级不超限；最多 50 个。
     * 子项已有父项时改挂（覆盖）。
     */
    @Transactional(rollbackFor = Exception.class)
    public ChildrenResponse attach(String parentKey, String childKey, SteadTrackPrincipal principal) {
        WorkItemQueryService.ItemContext context = requireWritableParent(parentKey, principal);
        WorkItem parent = context.item();
        Project project = context.project();
        if (!TYPE_REQUIREMENT.equals(parent.getType())) {
            throw invalidParentType();
        }

        WorkItem child = requireChild(project, childKey);
        ensureNoCycle(child, parent.getId());
        ensureDepthWithinLimit(parent, child);

        if (Objects.equals(child.getParentId(), parent.getId())) {
            return buildChildren(parent);
        }
        long childCount = workItemMapper.countChildren(parent.getId(), child.getId());
        if (childCount >= MAX_CHILDREN) {
            throw new BadRequestException(ErrorCode.CHILD_LIMIT_EXCEEDED,
                    "单个父项最多 " + MAX_CHILDREN + " 个子项");
        }

        int affected = workItemMapper.updateParentId(child.getId(), parent.getId());
        if (affected == 0) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        eventService.append(child.getId(), "parent_id", text(child.getParentId()),
                text(parent.getId()), principal.userId());
        log.info("work item attached childKey={} parentKey={} actorId={}", child.getItemKey(),
                parent.getItemKey(), principal.userId());
        return buildChildren(parent);
    }

    /**
     * 解除子项：只清除「确实挂在该父项下」的子项；无父项或挂在他处时幂等 204。
     */
    @Transactional(rollbackFor = Exception.class)
    public void detach(String parentKey, String childKey, SteadTrackPrincipal principal) {
        WorkItemQueryService.ItemContext context = requireWritableParent(parentKey, principal);
        WorkItem parent = context.item();
        WorkItem child = requireChild(context.project(), childKey);

        if (child.getParentId() == null
                || !Objects.equals(child.getParentId(), parent.getId())) {
            return;
        }
        int affected = workItemMapper.updateParentId(child.getId(), null);
        if (affected == 0) {
            return;
        }
        eventService.append(child.getId(), "parent_id", text(child.getParentId()), null,
                principal.userId());
        log.info("work item detached childKey={} parentKey={} actorId={}", child.getItemKey(),
                parent.getItemKey(), principal.userId());
    }

    /**
     * PATCH parentId 的校验（父项同项目且未删 4001；非 REQUIREMENT 4007；
     * 循环 4008；层级超限 4007；超过 50 个 4009）。
     *
     * @param child   被编辑的工作项
     * @param parentId 目标父项；{@code null} 表示脱离父项
     */
    public void validateParentForPatch(Project project, WorkItem child, Long parentId) {
        if (parentId == null) {
            return;
        }
        WorkItem parent = workItemMapper.findByIdIncludingDeleted(parentId);
        if (parent == null || !Objects.equals(parent.getProjectId(), project.getId())
                || parent.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        if (!TYPE_REQUIREMENT.equals(parent.getType())) {
            throw invalidParentType();
        }
        ensureNoCycle(child, parentId);
        ensureDepthWithinLimit(parent, child);
        long childCount = workItemMapper.countChildren(parentId, child.getId());
        if (childCount >= MAX_CHILDREN) {
            throw new BadRequestException(ErrorCode.CHILD_LIMIT_EXCEEDED,
                    "单个父项最多 " + MAX_CHILDREN + " 个子项");
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private WorkItemQueryService.ItemContext requireWritableParent(String parentKey,
            SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
        WorkItemQueryService.ItemContext context = queryService.requireContext(parentKey);
        queryService.requireMember(context.project());
        queryService.requireActive(context.project());
        if (context.item().getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        requireParentEditPermission(context.project(), context.item(), principal);
        return context;
    }

    private void requireParentEditPermission(Project project, WorkItem parent,
            SteadTrackPrincipal principal) {
        String key = project.getKey();
        if (permissionService.has(key, ProjectPermission.EDIT_ANY)) {
            return;
        }
        long userId = principal.userId();
        boolean own = Objects.equals(userId, parent.getReporterId())
                || Objects.equals(userId, parent.getAssigneeId());
        if (permissionService.has(key, ProjectPermission.EDIT_OWN) && own) {
            return;
        }
        throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
    }

    private WorkItem requireChild(Project project, String childKey) {
        WorkItemQueryService.ItemContext childContext = queryService.requireContext(childKey);
        WorkItem child = childContext.item();
        if (!Objects.equals(child.getProjectId(), project.getId())
                || child.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return child;
    }

    /**
     * 多级层级（STEADTRACK-18）：父项自身深度 + 子项子树高度不得超过 maxDepth。
     *
     * <p>例：maxDepth=5 时，深度 3 的需求下可挂高度 2 的子树（3+2=5）；
     * 深度 4 的需求下只能挂叶子（4+1=5）。</p>
     */
    private void ensureDepthWithinLimit(WorkItem parent, WorkItem child) {
        int totalDepth = depthOf(parent) + heightOf(child);
        if (totalDepth > maxDepth) {
            throw new BadRequestException(ErrorCode.INVALID_PARENT_TYPE,
                    "父子层级超过最大深度（最多 " + maxDepth + " 层）");
        }
    }

    /**
     * 节点自身深度：根 = 1。遍历受 maxDepth 与 visited 保护，脏数据成环时不无限循环。
     */
    private int depthOf(WorkItem node) {
        int depth = 1;
        Set<Long> visited = new HashSet<>();
        if (node.getId() != null) {
            visited.add(node.getId());
        }
        Long cursor = node.getParentId();
        while (cursor != null && depth <= maxDepth && visited.add(cursor)) {
            WorkItem parent = workItemMapper.findByIdIncludingDeleted(cursor);
            if (parent == null) {
                break;
            }
            depth++;
            cursor = parent.getParentId();
        }
        return depth;
    }

    /**
     * 子树高度（含自身）：叶子 = 1。按层 BFS，最多下探到 maxDepth 层。
     */
    private int heightOf(WorkItem node) {
        if (node.getId() == null) {
            return 1;
        }
        int height = 1;
        Set<Long> visited = new HashSet<>();
        visited.add(node.getId());
        List<Long> frontier = List.of(node.getId());
        while (!frontier.isEmpty() && height < maxDepth) {
            List<Long> next = new ArrayList<>();
            for (Long id : frontier) {
                for (Long childId : workItemMapper.findChildIds(id)) {
                    if (visited.add(childId)) {
                        next.add(childId);
                    }
                }
            }
            if (next.isEmpty()) {
                break;
            }
            height++;
            frontier = next;
        }
        return height;
    }

    /**
     * 沿 parent_id 上溯；遇到子项自身即循环。同时防御脏数据形成的环。
     */
    private void ensureNoCycle(WorkItem child, long parentId) {
        if (child.getId() != null && parentId == child.getId()) {
            throw cycle();
        }
        Long cursor = parentId;
        Set<Long> visited = new HashSet<>();
        int walked = 0;
        while (cursor != null) {
            if (Objects.equals(cursor, child.getId())) {
                throw cycle();
            }
            if (!visited.add(cursor) || ++walked > MAX_ANCESTOR_WALK) {
                throw cycle();
            }
            WorkItem node = workItemMapper.findByIdIncludingDeleted(cursor);
            if (node == null) {
                return;
            }
            cursor = node.getParentId();
        }
    }

    private ChildrenResponse buildChildren(WorkItem parent) {
        List<WorkItemViewRow> rows = workItemMapper.listChildren(parent.getId());
        int total = rows.size();
        int done = (int) rows.stream()
                .filter(row -> "done".equals(row.getStateCategory()))
                .count();
        int percent = total == 0 ? 0 : (int) Math.round(done * 100.0 / total);
        List<WorkItemSummary> list = rows.stream()
                .map(WorkItemQueryService::toSummary)
                .toList();
        return new ChildrenResponse(parent.getItemKey(), parent.getType(),
                depthOf(parent), maxDepth,
                new ChildrenResponse.ChildProgress(done, total, percent), list);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static BadRequestException invalidParentType() {
        return new BadRequestException(ErrorCode.INVALID_PARENT_TYPE,
                "父项必须是 REQUIREMENT 类型");
    }

    private static BadRequestException cycle() {
        return new BadRequestException(ErrorCode.PARENT_CHILD_CYCLE,
                "父子关系存在循环引用");
    }
}