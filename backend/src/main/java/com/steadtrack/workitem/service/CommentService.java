// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.Comment;
import com.steadtrack.workitem.domain.CommentViewRow;
import com.steadtrack.workitem.dto.CommentCreateRequest;
import com.steadtrack.workitem.dto.CommentResponse;
import com.steadtrack.workitem.dto.CommentUpdateRequest;
import com.steadtrack.workitem.repository.CommentMapper;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 评论（FR-ITEM-06）：创建、列表（含已删占位）、5 分钟内编辑、作者软删。
 *
 * <p>评论不写 {@code work_item_event}（时间线只展示工作项字段变更）；
 * 工作项详情/列表的 {@code commentCount} 由查询 SQL 聚合。</p>
 */
@Service
public class CommentService {

    private static final Logger log = LoggerFactory.getLogger(CommentService.class);

    private static final int MAX_BODY_LENGTH = 10_000;
    private static final Duration EDIT_WINDOW = Duration.ofMinutes(5);

    private final CommentMapper commentMapper;
    private final WorkItemMapper workItemMapper;
    private final ProjectMapper projectMapper;
    private final WorkItemQueryService queryService;
    private final PermissionService permissionService;
    private final UserQueryPort userQueryPort;
    private final ApplicationEventPublisher eventPublisher;

    public CommentService(CommentMapper commentMapper,
            WorkItemMapper workItemMapper,
            ProjectMapper projectMapper,
            WorkItemQueryService queryService,
            PermissionService permissionService,
            UserQueryPort userQueryPort,
            ApplicationEventPublisher eventPublisher) {
        this.commentMapper = commentMapper;
        this.workItemMapper = workItemMapper;
        this.projectMapper = projectMapper;
        this.queryService = queryService;
        this.permissionService = permissionService;
        this.userQueryPort = userQueryPort;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 评论分页（created_at DESC, id DESC；第 1 页为最新 20 条）；
     * 已删评论仍返回占位，工作项已删除时仍可读。
     */
    public PageResult<CommentResponse> list(String itemKey, int page, int size,
            SteadTrackPrincipal principal) {
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        queryService.requireMember(context.project());
        queryService.requirePermission(context.project(), ProjectPermission.VIEW);
        long itemId = context.item().getId();
        long total = commentMapper.countByItemId(itemId);
        String itemKeyValue = context.item().getItemKey();
        List<CommentResponse> list = total == 0
                ? List.of()
                : commentMapper.pageByItemId(itemId, size, (long) (page - 1) * size).stream()
                        .map(row -> toResponse(row, itemKeyValue, principal.userId()))
                        .toList();
        return new PageResult<>(list, total, page, size);
    }

    /**
     * 创建评论：项目成员且具备 CREATE_ITEM / EDIT_ANY / EDIT_OWN 之一（VIEWER 403）。
     */
    @Transactional(rollbackFor = Exception.class)
    public CommentResponse create(String itemKey, CommentCreateRequest request,
            SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        Project project = context.project();
        queryService.requireMember(project);
        if (!canComment(project)) {
            throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT,
                    ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
        if (context.item().getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        queryService.requireActive(project);

        String body = requireBody(request.body());
        Comment comment = new Comment();
        comment.setItemId(context.item().getId());
        comment.setAuthorId(principal.userId());
        comment.setBody(body);
        commentMapper.insert(comment);

        log.info("comment created itemKey={} commentId={} actorId={}", context.item().getItemKey(),
                comment.getId(), principal.userId());
        // 评论通知（含 @ 解析）在事务提交后由 notification 模块消费。
        // 事件里带正文，监听端据此解析 @；编辑评论不发布事件（不补发，避免刷屏）。
        eventPublisher.publishEvent(new WorkItemDomainEvent(
                WorkItemDomainEvent.Type.COMMENTED,
                context.item().getId(),
                project.getId(),
                context.item().getItemKey(),
                principal.userId(),
                null,
                context.item().getAssigneeId(),
                context.item().getAssigneeId(),
                context.item().getStateId(),
                context.item().getStateId(),
                null,
                null,
                comment.getId(),
                body,
                comment.getId(),
                OffsetDateTime.now()));
        Comment created = commentMapper.findByIdIncludingDeleted(comment.getId());
        UserAuthSnapshot author = userQueryPort.findById(principal.userId());
        return toResponse(created, context.item().getItemKey(), principal.userId(), author);
    }

    /**
     * 编辑评论：仅作者本人；创建后 5 分钟内；{@code edited_at} 只写首次值。
     */
    @Transactional(rollbackFor = Exception.class)
    public CommentResponse update(long commentId, CommentUpdateRequest request,
            SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        Comment comment = requireComment(commentId);
        if (!Objects.equals(comment.getAuthorId(), principal.userId())) {
            throw new ForbiddenException(ErrorCode.COMMENT_NOT_AUTHOR,
                    ErrorCode.COMMENT_NOT_AUTHOR.message());
        }
        if (comment.getDeletedAt() != null) {
            throw notFound();
        }
        if (!withinEditWindow(comment.getCreatedAt())) {
            throw new ConflictException(ErrorCode.COMMENT_EDIT_EXPIRED,
                    ErrorCode.COMMENT_EDIT_EXPIRED.message());
        }
        String body = requireBody(request.body());
        int affected = commentMapper.updateBody(commentId, body);
        if (affected == 0) {
            Comment latest = commentMapper.findByIdIncludingDeleted(commentId);
            if (latest == null || latest.getDeletedAt() != null) {
                throw notFound();
            }
            throw new ConflictException(ErrorCode.COMMENT_EDIT_EXPIRED,
                    ErrorCode.COMMENT_EDIT_EXPIRED.message());
        }
        Comment updated = commentMapper.findByIdIncludingDeleted(commentId);
        String itemKey = requireItemKey(updated.getItemId());
        log.info("comment updated commentId={} actorId={}", commentId, principal.userId());
        return toResponse(updated, itemKey, principal.userId(),
                userQueryPort.findById(updated.getAuthorId()));
    }

    /**
     * 删除评论：作者本人或项目 OWNER/ADMIN（EDIT_ANY）；软删、幂等。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(long commentId, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        Comment comment = requireComment(commentId);
        boolean author = Objects.equals(comment.getAuthorId(), principal.userId());
        boolean admin = false;
        if (!author) {
            Project project = requireProjectOf(comment.getItemId());
            queryService.requireMember(project);
            queryService.requirePermission(project, ProjectPermission.EDIT_ANY);
            admin = true;
        }
        if (comment.getDeletedAt() != null) {
            return;
        }
        int affected = commentMapper.softDelete(commentId);
        if (affected == 0) {
            return;
        }
        if (admin) {
            log.info("comment deleted by project admin commentId={} authorId={} actorId={}",
                    commentId, comment.getAuthorId(), principal.userId());
        } else {
            log.info("comment deleted commentId={} actorId={}", commentId, principal.userId());
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private boolean canComment(Project project) {
        String key = project.getKey();
        return permissionService.has(key, ProjectPermission.CREATE_ITEM)
                || permissionService.has(key, ProjectPermission.EDIT_ANY)
                || permissionService.has(key, ProjectPermission.EDIT_OWN);
    }

    private Comment requireComment(long commentId) {
        Comment comment = commentMapper.findByIdIncludingDeleted(commentId);
        if (comment == null) {
            throw notFound();
        }
        return comment;
    }

    private Project requireProjectOf(long itemId) {
        var item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null) {
            throw notFound();
        }
        Project project = projectMapper.findByIdActive(item.getProjectId());
        if (project == null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                    ErrorCode.WORK_ITEM_NOT_FOUND.message());
        }
        return project;
    }

    private String requireItemKey(long itemId) {
        var item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null) {
            throw notFound();
        }
        return item.getItemKey();
    }

    private static String requireBody(String raw) {
        if (raw == null) {
            throw validation("评论内容不能为空");
        }
        String body = raw.trim();
        if (body.isEmpty() || body.length() > MAX_BODY_LENGTH) {
            throw validation("评论内容长度必须为 1–" + MAX_BODY_LENGTH);
        }
        return body;
    }

    private static boolean withinEditWindow(OffsetDateTime createdAt) {
        if (createdAt == null) {
            return false;
        }
        return Duration.between(createdAt, OffsetDateTime.now()).compareTo(EDIT_WINDOW) <= 0;
    }

    private CommentResponse toResponse(CommentViewRow row, String itemKey, long currentUserId) {
        boolean deleted = row.getDeletedAt() != null;
        boolean editable = !deleted
                && Objects.equals(row.getAuthorId(), currentUserId)
                && withinEditWindow(row.getCreatedAt());
        return new CommentResponse(
                row.getId(),
                itemKey,
                row.getAuthorId(),
                row.getAuthorName(),
                row.getAuthorAvatarUrl(),
                deleted ? "" : row.getBody(),
                row.getEditedAt() != null,
                row.getEditedAt(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                deleted,
                row.getDeletedAt(),
                editable);
    }

    /**
     * 创建后的响应：作者昵称/头像走 user 模块端口。
     */
    private CommentResponse toResponse(Comment comment, String itemKey, long currentUserId,
            UserAuthSnapshot author) {
        boolean deleted = comment.getDeletedAt() != null;
        return new CommentResponse(
                comment.getId(),
                itemKey,
                comment.getAuthorId(),
                author == null ? null : author.displayName(),
                author == null ? null : author.avatarUrl(),
                deleted ? "" : comment.getBody(),
                comment.getEditedAt() != null,
                comment.getEditedAt(),
                comment.getCreatedAt(),
                comment.getUpdatedAt(),
                deleted,
                comment.getDeletedAt(),
                !deleted && withinEditWindow(comment.getCreatedAt()));
    }

    private static void requirePrincipal(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
    }

    private static BadRequestException validation(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }

    private static NotFoundException notFound() {
        return new NotFoundException(ErrorCode.COMMENT_NOT_FOUND,
                ErrorCode.COMMENT_NOT_FOUND.message());
    }
}