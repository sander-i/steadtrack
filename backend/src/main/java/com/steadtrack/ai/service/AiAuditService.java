// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobEvent;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.notification.domain.Notification;
import com.steadtrack.notification.domain.NotificationType;
import com.steadtrack.notification.repository.NotificationMapper;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectMember;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.Comment;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.CommentMapper;
import com.steadtrack.workitem.service.WorkItemEventService;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * AI 自动化审计、事件、评论与站内通知（STEADTRACK-31 §9）。
 *
 * <p>所有对外文本先经 {@link AiSanitizer} 脱敏；评论带统一前缀「🤖 AI 自动化」；
 * 任务事件通过 {@link AiRepository#appendEvent} 在任务行锁内单调递增 seq。</p>
 */
@Service
public class AiAuditService {

    public static final String COMMENT_PREFIX = "🤖 AI 自动化";

    private final AiRepository repository;
    private final AiSanitizer sanitizer;
    private final WorkItemEventService workItemEventService;
    private final CommentMapper commentMapper;
    private final NotificationMapper notificationMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final UserQueryPort userQueryPort;

    public AiAuditService(AiRepository repository, AiSanitizer sanitizer,
            WorkItemEventService workItemEventService, CommentMapper commentMapper,
            NotificationMapper notificationMapper, ProjectMemberMapper projectMemberMapper,
            UserQueryPort userQueryPort) {
        this.repository = repository;
        this.sanitizer = sanitizer;
        this.workItemEventService = workItemEventService;
        this.commentMapper = commentMapper;
        this.notificationMapper = notificationMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.userQueryPort = userQueryPort;
    }

    /** 追加任务事件（调用方应已通过 job 或锁持有任务行）。 */
    public JobEvent appendJobEvent(Job job, String eventType, String message,
            Map<String, Object> data) {
        Map<String, Object> safeData = sanitizer.maskMap(data == null ? Map.of() : data);
        String safeMessage = sanitizer.maskAndTrim(message, 4000);
        return repository.appendEvent(job.id(), job.projectId(), eventType,
                safeMessage == null ? "" : safeMessage, safeData);
    }

    /** 追加项目级配置审计事件（job_id 为空）。 */
    public JobEvent appendConfigEvent(long projectId, String eventType, String message,
            Map<String, Object> data) {
        Map<String, Object> safeData = sanitizer.maskMap(data == null ? Map.of() : data);
        String safeMessage = sanitizer.maskAndTrim(message, 4000);
        return repository.appendEvent(null, projectId, eventType,
                safeMessage == null ? "" : safeMessage, safeData);
    }

    /** 追加全局配置审计事件（job_id 与 project_id 均为空，STEADTRACK-34）。 */
    public JobEvent appendGlobalConfigEvent(String eventType, String message,
            Map<String, Object> data) {
        Map<String, Object> safeData = sanitizer.maskMap(data == null ? Map.of() : data);
        String safeMessage = sanitizer.maskAndTrim(message, 4000);
        return repository.appendEvent(null, null, eventType,
                safeMessage == null ? "" : safeMessage, safeData);
    }

    /** 写入工作项事件。 */
    public long appendWorkItemEvent(long itemId, String field, String oldValue, String newValue,
            long actorId) {
        return workItemEventService.append(itemId, field,
                sanitizer.maskAndTrim(oldValue, 2000),
                sanitizer.maskAndTrim(newValue, 2000), actorId);
    }

    /** 写入带统一前缀的 AI 评论，返回评论 ID。 */
    public long addComment(long itemId, long authorId, String body) {
        String safe = sanitizer.mask(body == null ? "" : body);
        String text = safe.startsWith(COMMENT_PREFIX) ? safe : COMMENT_PREFIX + "｜" + safe;
        if (text.length() > 20000) {
            text = text.substring(0, 20000) + "\n…（已截断）";
        }
        Comment comment = new Comment();
        comment.setItemId(itemId);
        comment.setAuthorId(authorId);
        comment.setBody(text);
        commentMapper.insert(comment);
        return comment.getId() == null ? 0L : comment.getId();
    }

    /** 向工作项报告人、负责人、项目负责人及项目管理员发送任务通知（幂等）。 */
    public void notifyJobStakeholders(Project project, WorkItem item, Long actorId,
            String eventKey, String title, String body) {
        Set<Long> recipients = new LinkedHashSet<>();
        if (item.getReporterId() != null) {
            recipients.add(item.getReporterId());
        }
        if (item.getAssigneeId() != null) {
            recipients.add(item.getAssigneeId());
        }
        if (project.getOwnerId() != null) {
            recipients.add(project.getOwnerId());
        }
        for (ProjectMember member : projectMemberMapper.findByProjectId(project.getId())) {
            if (member.getUserId() != null && ("ADMIN".equalsIgnoreCase(member.getRole())
                    || "OWNER".equalsIgnoreCase(member.getRole()))) {
                recipients.add(member.getUserId());
            }
        }
        String link = "/projects/" + project.getKey() + "/items/" + item.getItemKey();
        for (Long userId : recipients) {
            safeInsertNotification(userId, project, item, actorId, eventKey, title, body, link);
        }
    }

    /** 配置变更通知项目全部成员（幂等）。 */
    public void notifyProjectMembers(Project project, Long actorId, String eventKey, String title,
            String body, String link) {
        Set<Long> recipients = new LinkedHashSet<>();
        if (project.getOwnerId() != null) {
            recipients.add(project.getOwnerId());
        }
        for (ProjectMember member : projectMemberMapper.findByProjectId(project.getId())) {
            if (member.getUserId() != null) {
                recipients.add(member.getUserId());
            }
        }
        for (Long userId : recipients) {
            safeInsertNotification(userId, project, null, actorId, eventKey, title, body, link);
        }
    }

    private void safeInsertNotification(Long userId, Project project, WorkItem item, Long actorId,
            String eventKey, String title, String body, String link) {
        UserAuthSnapshot recipient = userQueryPort.findById(userId);
        if (recipient == null || !recipient.active()) {
            return;
        }
        Notification notification = new Notification();
        notification.setUserId(userId);
        notification.setType(NotificationType.AI_AUTOMATION.name());
        notification.setProjectId(project.getId());
        notification.setItemId(item == null ? null : item.getId());
        notification.setItemKey(item == null ? null : item.getItemKey());
        notification.setActorId(actorId);
        notification.setActorName(displayName(actorId));
        notification.setTitle(truncate(sanitizer.mask(title), 256));
        notification.setBody(truncate(sanitizer.mask(body), 512));
        notification.setLink(truncate(link, 512));
        notification.setDedupeKey(truncate(eventKey, 128));
        notification.setCreatedAt(OffsetDateTime.now());
        notificationMapper.insertIgnore(notification);
    }

    public String displayName(Long userId) {
        if (userId == null) {
            return "AI 自动化";
        }
        UserAuthSnapshot user = userQueryPort.findById(userId);
        if (user == null) {
            return "用户 " + userId;
        }
        String name = user.displayName() == null || user.displayName().isBlank()
                ? user.username() : user.displayName();
        return truncate(name, 64);
    }

    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 生成稳定的通知去重键。 */
    public static String dedupeKey(String scope, Object... parts) {
        StringBuilder sb = new StringBuilder(scope);
        for (Object part : parts) {
            sb.append(':').append(part);
        }
        return truncate(sb.toString(), 128);
    }

    public Map<String, Object> eventData(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return map;
    }
}
