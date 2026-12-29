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
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.Worklog;
import com.steadtrack.workitem.domain.WorklogViewRow;
import com.steadtrack.workitem.dto.WorklogCreateRequest;
import com.steadtrack.workitem.dto.WorklogListResponse;
import com.steadtrack.workitem.dto.WorklogResponse;
import com.steadtrack.workitem.dto.WorklogUpdateRequest;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.repository.WorklogMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 工时登记（M3-2 W-01，设计 §3.3 / §4.4）。
 *
 * <p>权限复用现有权限位，不新增（设计 §2 D-8）：查看 {@code VIEW}；登记
 * {@code EDIT_OWN} 或 {@code EDIT_ANY}；编辑/删除本人记录无需额外权限，
 * 他人的记录需要 {@code EDIT_ANY}（3031）。</p>
 *
 * <p>工时是明细记录，删除为物理删除且幂等（不存在返回 204）。归档项目
 * 拒绝一切写入（3003），已软删工作项拒绝写入（4002）。</p>
 */
@Service
public class WorklogService {

    private static final Logger log = LoggerFactory.getLogger(WorklogService.class);

    /** 单条工时上限：一天不应超过 24 小时（数据库 ck_worklog_hours 兜底）。 */
    private static final BigDecimal MAX_HOURS = new BigDecimal("24");

    /** 备注列长度上限，与 {@code worklog.note varchar(512)} 一致。 */
    private static final int NOTE_MAX_LENGTH = 512;

    private final WorklogMapper worklogMapper;
    private final WorkItemMapper workItemMapper;
    private final ProjectMapper projectMapper;
    private final WorkItemQueryService queryService;
    private final PermissionService permissionService;
    private final ZoneId zoneId;

    public WorklogService(WorklogMapper worklogMapper,
            WorkItemMapper workItemMapper,
            ProjectMapper projectMapper,
            WorkItemQueryService queryService,
            PermissionService permissionService,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.worklogMapper = worklogMapper;
        this.workItemMapper = workItemMapper;
        this.projectMapper = projectMapper;
        this.queryService = queryService;
        this.permissionService = permissionService;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 工时列表（{@code work_date DESC, id DESC}），含合计与工作项预估工时。
     *
     * <p>与评论一致：工作项已软删时列表仍可读（历史保留），只是不能再写入。</p>
     */
    public WorklogListResponse list(String itemKey, SteadTrackPrincipal principal) {
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        queryService.requireMember(project);
        queryService.requirePermission(project, ProjectPermission.VIEW);

        long itemId = context.item().getId();
        String itemKeyValue = context.item().getItemKey();
        List<WorklogResponse> list = worklogMapper.findByItemId(itemId).stream()
                .map(row -> toResponse(row, itemKeyValue, principal, project))
                .toList();
        return new WorklogListResponse(
                list,
                worklogMapper.sumHoursByItemId(itemId),
                context.item().getEstimateHours());
    }

    /**
     * 登记工时：项目成员且具备 EDIT_OWN 或 EDIT_ANY。
     */
    @Transactional(rollbackFor = Exception.class)
    public WorklogResponse create(String itemKey, WorklogCreateRequest request,
            SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        queryService.requireMember(project);
        if (!canLog(project)) {
            throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                    ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
        if (context.item().getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        queryService.requireActive(project);

        Worklog worklog = new Worklog();
        worklog.setItemId(context.item().getId());
        worklog.setUserId(principal.userId());
        worklog.setWorkDate(validateWorkDate(request.workDate()));
        worklog.setHours(validateHours(request.hours()));
        worklog.setNote(validateNote(request.note()));
        worklogMapper.insert(worklog);

        log.info("worklog created itemKey={} worklogId={} hours={} actorId={}", itemKey,
                worklog.getId(), worklog.getHours(), principal.userId());
        return toResponse(requireWorklog(worklog.getId()), itemKey, principal, project);
    }

    /**
     * 编辑工时：本人或 EDIT_ANY；校验与新建一致。
     */
    @Transactional(rollbackFor = Exception.class)
    public WorklogResponse update(long worklogId, WorklogUpdateRequest request,
            SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        WorklogViewRow row = requireWorklog(worklogId);
        Project project = requireProjectOf(row.getItemId());
        queryService.requireMember(project);
        requireEditable(row, principal, project);
        requireItemWritable(row.getItemId());
        queryService.requireActive(project);

        LocalDate workDate = validateWorkDate(request.workDate());
        BigDecimal hours = validateHours(request.hours());
        String note = validateNote(request.note());
        worklogMapper.updateWorklog(worklogId, workDate, hours, note);

        log.info("worklog updated worklogId={} hours={} actorId={}", worklogId, hours,
                principal.userId());
        return toResponse(requireWorklog(worklogId), requireItemKey(row.getItemId()), principal,
                project);
    }

    /**
     * 删除工时：本人或 EDIT_ANY；物理删除、幂等（不存在返回 204）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(long worklogId, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        WorklogViewRow row = worklogMapper.findViewById(worklogId);
        if (row == null) {
            // 幂等：不存在即视为已删除。
            return;
        }
        Project project = requireProjectOf(row.getItemId());
        queryService.requireMember(project);
        requireEditable(row, principal, project);
        requireItemWritable(row.getItemId());
        queryService.requireActive(project);

        worklogMapper.deleteWorklog(worklogId);
        log.info("worklog deleted worklogId={} actorId={}", worklogId, principal.userId());
    }

    // ------------------------------------------------------------------
    // 权限与上下文
    // ------------------------------------------------------------------

    /**
     * 登记权限：与评论的 canComment 同构，但只认 EDIT_OWN / EDIT_ANY（设计 §4.3）。
     */
    private boolean canLog(Project project) {
        String key = project.getKey();
        return permissionService.has(key, ProjectPermission.EDIT_OWN)
                || permissionService.has(key, ProjectPermission.EDIT_ANY);
    }

    /**
     * 编辑/删除权限：本人放行；他人需要 EDIT_ANY，否则 3031。
     */
    private void requireEditable(WorklogViewRow row, SteadTrackPrincipal principal, Project project) {
        if (Objects.equals(row.getUserId(), principal.userId())) {
            return;
        }
        if (permissionService.has(project.getKey(), ProjectPermission.EDIT_ANY)) {
            return;
        }
        throw new ForbiddenException(ErrorCode.WORKLOG_NOT_OWNER,
                ErrorCode.WORKLOG_NOT_OWNER.message());
    }

    /**
     * 工作项已软删时拒绝写入（设计 §10 Q-03：不允许登记到已删除工作项）。
     */
    private void requireItemWritable(long itemId) {
        WorkItem item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        if (item.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
    }

    private WorklogViewRow requireWorklog(long worklogId) {
        WorklogViewRow row = worklogMapper.findViewById(worklogId);
        if (row == null) {
            throw new NotFoundException(ErrorCode.WORKLOG_NOT_FOUND,
                    ErrorCode.WORKLOG_NOT_FOUND.message());
        }
        return row;
    }

    private Project requireProjectOf(long itemId) {
        WorkItem item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        Project project = projectMapper.findByIdActive(item.getProjectId());
        if (project == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return project;
    }

    private String requireItemKey(long itemId) {
        WorkItem item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return item.getItemKey();
    }

    // ------------------------------------------------------------------
    // 字段校验
    // ------------------------------------------------------------------

    private static BigDecimal validateHours(BigDecimal hours) {
        if (hours == null) {
            throw validation("hours 不能为空");
        }
        if (hours.signum() <= 0 || hours.compareTo(MAX_HOURS) > 0) {
            throw validation("hours 必须大于 0 且不超过 24");
        }
        if (hours.stripTrailingZeros().scale() > 2) {
            throw validation("hours 最多 2 位小数");
        }
        return hours;
    }

    /**
     * 日期不能晚于「今天」（按业务时区，避免容器 UTC 与用户本地日期不一致）。
     */
    private LocalDate validateWorkDate(LocalDate workDate) {
        if (workDate == null) {
            throw validation("workDate 不能为空");
        }
        if (workDate.isAfter(LocalDate.now(zoneId))) {
            throw new BadRequestException(ErrorCode.WORKLOG_DATE_FUTURE,
                    ErrorCode.WORKLOG_DATE_FUTURE.message());
        }
        return workDate;
    }

    private static String validateNote(String raw) {
        if (raw == null) {
            return null;
        }
        String note = raw.trim();
        if (note.isEmpty()) {
            return null;
        }
        if (note.length() > NOTE_MAX_LENGTH) {
            throw validation("note 长度不能超过 " + NOTE_MAX_LENGTH);
        }
        return note;
    }

    private static void requirePrincipal(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
    }

    private static BadRequestException validation(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }

    // ------------------------------------------------------------------
    // 响应组装
    // ------------------------------------------------------------------

    private WorklogResponse toResponse(WorklogViewRow row, String itemKey,
            SteadTrackPrincipal principal, Project project) {
        boolean editable = Objects.equals(row.getUserId(), principal.userId())
                || permissionService.has(project.getKey(), ProjectPermission.EDIT_ANY);
        return new WorklogResponse(
                row.getId(),
                itemKey,
                row.getUserId(),
                row.getUserName(),
                row.getWorkDate(),
                row.getHours(),
                row.getNote(),
                editable,
                row.getCreatedAt(),
                row.getUpdatedAt());
    }
}
