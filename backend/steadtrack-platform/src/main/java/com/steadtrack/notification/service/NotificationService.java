// SPDX-License-Identifier: MIT
package com.steadtrack.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.event.BatchWorkItemEvent;
import com.steadtrack.common.event.WorkItemDomainEvent;
import com.steadtrack.common.event.WorkItemVerificationEvent;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.common.web.Paging;
import com.steadtrack.notification.domain.Notification;
import com.steadtrack.notification.domain.NotificationType;
import com.steadtrack.notification.dto.NotificationPageQuery;
import com.steadtrack.notification.dto.NotificationResponse;
import com.steadtrack.notification.repository.NotificationMapper;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.ProjectMemberMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserPreferencePort;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 站内通知核心服务（M3 §4.4）：收件人计算、偏好过滤、幂等落库、查询与已读。
 *
 * <p>通知在业务事务提交后由 {@link NotificationEventListener} 调用；本服务不开启
 * 自己的事务——每条插入都是独立的幂等语句（{@code ON CONFLICT DO NOTHING}），
 * 一条失败不影响其余收件人，也不会回滚已提交的业务。</p>
 *
 * <p>收件人统一过滤（设计 §4.4）：排除操作人、必须是项目成员、账号 ACTIVE、
 * 偏好未关闭；{@code MENTIONED} 恒开，不查偏好。</p>
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private static final int TITLE_MAX = 256;
    private static final int BODY_MAX = 512;
    private static final int LINK_MAX = 512;
    private static final int DEDUPE_MAX = 128;
    private static final int COMMENT_BODY_MAX = 200;
    private static final int BATCH_BODY_KEYS = 5;

    private final NotificationMapper notificationMapper;
    private final WorkItemMapper workItemMapper;
    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final UserQueryPort userQueryPort;
    private final UserPreferencePort userPreferencePort;
    private final MentionParser mentionParser;
    private final NotificationMailService notificationMailService;

    public NotificationService(NotificationMapper notificationMapper,
            WorkItemMapper workItemMapper,
            ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper,
            WorkflowStateMapper workflowStateMapper,
            UserQueryPort userQueryPort,
            UserPreferencePort userPreferencePort,
            MentionParser mentionParser) {
        this(notificationMapper, workItemMapper, projectMapper, projectMemberMapper,
                workflowStateMapper, userQueryPort, userPreferencePort, mentionParser, null);
    }

    @Autowired
    public NotificationService(NotificationMapper notificationMapper,
            WorkItemMapper workItemMapper,
            ProjectMapper projectMapper,
            ProjectMemberMapper projectMemberMapper,
            WorkflowStateMapper workflowStateMapper,
            UserQueryPort userQueryPort,
            UserPreferencePort userPreferencePort,
            MentionParser mentionParser,
            NotificationMailService notificationMailService) {
        this.notificationMapper = notificationMapper;
        this.workItemMapper = workItemMapper;
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.userQueryPort = userQueryPort;
        this.userPreferencePort = userPreferencePort;
        this.mentionParser = mentionParser;
        this.notificationMailService = notificationMailService;
    }

    // ------------------------------------------------------------------
    // 生成
    // ------------------------------------------------------------------

    /**
     * 单条事件入口。
     *
     * <p>所有「无法生成」的情形都静默返回：工作项已删除、项目不存在、
     * 收件人为空。通知不是业务数据，缺失不应影响调用方。</p>
     */
    public void handle(WorkItemDomainEvent event) {
        if (event == null || event.type() == null) {
            return;
        }
        WorkItem item = workItemMapper.findByIdIncludingDeleted(event.itemId());
        if (item == null) {
            log.debug("skip notification: item {} not found", event.itemId());
            return;
        }
        // 恢复事件针对的正是已删除项；其余事件对已删除项不再发通知。
        if (item.getDeletedAt() != null && event.type() != WorkItemDomainEvent.Type.RESTORED) {
            return;
        }
        Project project = projectMapper.findByIdActive(event.projectId());
        if (project == null) {
            return;
        }

        String actorName = resolveActorName(event.actorId(), event.actorName());
        long actorId = event.actorId();
        long projectId = project.getId();

        switch (event.type()) {
            case ASSIGNED -> handleAssigned(event, item, project, actorId, actorName);
            case STATE_CHANGED -> handleStateChanged(event, item, project, actorId, actorName);
            case COMMENTED -> handleCommented(event, item, project, actorId, actorName);
            case RESTORED -> handleRestored(event, item, project, actorId, actorName);
            default -> log.debug("unhandled notification event type {}", event.type());
        }
        log.debug("notification handled type={} itemId={} projectId={} actorId={}",
                event.type(), item.getId(), projectId, actorId);
    }

    private void handleAssigned(WorkItemDomainEvent event, WorkItem item, Project project,
            long actorId, String actorName) {
        Long assigneeId = event.newAssigneeId() != null
                ? event.newAssigneeId() : item.getAssigneeId();
        if (assigneeId == null || !isEligible(assigneeId, actorId, project.getId(),
                NotificationType.ASSIGNED)) {
            return;
        }
        String title = "指派给你 · " + item.getItemKey();
        String body = truncate(item.getTitle(), COMMENT_BODY_MAX);
        String link = itemLink(project.getKey(), item.getItemKey());
        // 格式 assign:{itemId}:{userId}:{newAssigneeId}:{eventId}；ASSIGNED 的收件人
        // 就是新负责人，故 userId 与 newAssigneeId 相同。
        String dedupe = "assign:" + item.getId() + ":" + assigneeId + ":"
                + assigneeId + ":" + event.eventId();
        insert(assigneeId, NotificationType.ASSIGNED, project.getId(), item, event.commentId(),
                actorId, actorName, title, body, link, dedupe);
    }

    private void handleStateChanged(WorkItemDomainEvent event, WorkItem item, Project project,
            long actorId, String actorName) {
        if (event.newStateId() == null) {
            return;
        }
        String stateName = resolveStateName(event, item, project.getId());
        String title = stateName == null
                ? "状态已更新 · " + item.getItemKey()
                : "状态改为「" + stateName + "」 · " + item.getItemKey();
        String body = truncate(item.getTitle(), COMMENT_BODY_MAX);
        String link = itemLink(project.getKey(), item.getItemKey());
        String dedupeSuffix = ":" + event.newStateId() + ":" + event.eventId();
        for (long userId : responsibleRecipients(item, actorId, project.getId(),
                NotificationType.STATE_CHANGED)) {
            insert(userId, NotificationType.STATE_CHANGED, project.getId(), item, null,
                    actorId, actorName, title, body, link,
                    "state:" + item.getId() + ":" + userId + dedupeSuffix);
        }
    }

    private void handleCommented(WorkItemDomainEvent event, WorkItem item, Project project,
            long actorId, String actorName) {
        long projectId = project.getId();
        String link = itemLink(project.getKey(), item.getItemKey());
        if (event.commentId() != null) {
            link = link + "#comment-" + event.commentId();
        }
        String body = truncate(event.commentBody(), COMMENT_BODY_MAX);

        // 先算 @ 提及：被 @ 的人只收 MENTIONED，不再收 COMMENTED（设计 §3.1 互斥）。
        Set<Long> mentioned = resolveMentioned(event.commentBody(), actorId, projectId);
        for (long userId : mentioned) {
            insert(userId, NotificationType.MENTIONED, projectId, item, event.commentId(),
                    actorId, actorName,
                    "提到了你 · " + item.getItemKey(),
                    body, link, "mention:" + event.commentId() + ":" + userId);
        }

        Set<Long> commentRecipients = responsibleRecipients(item, actorId, projectId,
                NotificationType.COMMENTED);
        commentRecipients.removeAll(mentioned);
        for (long userId : commentRecipients) {
            insert(userId, NotificationType.COMMENTED, projectId, item, event.commentId(),
                    actorId, actorName,
                    "评论了 " + item.getItemKey(),
                    body, link, "comment:" + event.commentId() + ":" + userId);
        }
    }

    private void handleRestored(WorkItemDomainEvent event, WorkItem item, Project project,
            long actorId, String actorName) {
        String title = "已恢复 · " + item.getItemKey();
        String body = truncate(item.getTitle(), COMMENT_BODY_MAX);
        String link = itemLink(project.getKey(), item.getItemKey());
        for (long userId : responsibleRecipients(item, actorId, project.getId(),
                NotificationType.RESTORED)) {
            insert(userId, NotificationType.RESTORED, project.getId(), item, null,
                    actorId, actorName, title, body, link,
                    "restore:" + item.getId() + ":" + userId + ":" + event.eventId());
        }
    }

    /**
     * BUG 验收结果通知（STEADTRACK-20）：只通知修复人（负责人）。
     *
     * <p>验证人自己就是负责人时按统一规则过滤（不发给自己）；负责人为空时
     * 无接收人，不打扰报告人——验收语义上的「修复人」就是负责人。</p>
     */
    public void handle(WorkItemVerificationEvent event) {
        if (event == null) {
            return;
        }
        WorkItem item = workItemMapper.findByIdIncludingDeleted(event.itemId());
        if (item == null || item.getDeletedAt() != null) {
            return;
        }
        Project project = projectMapper.findByIdActive(event.projectId());
        if (project == null) {
            return;
        }
        Long assigneeId = item.getAssigneeId();
        if (assigneeId == null
                || !isEligible(assigneeId, event.actorId(), project.getId(),
                        NotificationType.VERIFICATION)) {
            return;
        }
        boolean passed = "PASS".equals(event.conclusion());
        String title = (passed ? "验证通过 · " : "验证不通过 · ") + item.getItemKey();
        String body = truncate(item.getTitle(), COMMENT_BODY_MAX);
        if (event.note() != null && !event.note().isBlank()) {
            body = truncate(body + " — " + event.note(), BODY_MAX);
        }
        String link = itemLink(project.getKey(), item.getItemKey()) + "#verification";
        String dedupe = "verify:" + item.getId() + ":" + assigneeId + ":"
                + event.verificationId();
        insert(assigneeId, NotificationType.VERIFICATION, project.getId(), item, null,
                event.actorId(), event.actorName(), title, body, link, dedupe);
    }

    /**
     * 批量汇总入口（设计 §4.4.1）：同一批次内同一收件人只生成一条。
     */
    public void handle(BatchWorkItemEvent event) {
        if (event == null || event.type() == null || event.perUserItemKeys().isEmpty()) {
            return;
        }
        NotificationType type = event.type() == BatchWorkItemEvent.Type.ASSIGNED
                ? NotificationType.ASSIGNED : NotificationType.STATE_CHANGED;
        String batchPrefix = event.type() == BatchWorkItemEvent.Type.ASSIGNED
                ? "batch:assign:" : "batch:state:";
        String link = "/projects/" + event.projectKey() + "/items/";
        String actorName = resolveActorName(event.actorId(), event.actorName());

        for (Map.Entry<Long, List<String>> entry : event.perUserItemKeys().entrySet()) {
            long userId = entry.getKey();
            List<String> keys = entry.getValue();
            if (keys == null || keys.isEmpty()
                    || !isEligible(userId, event.actorId(), event.projectId(), type)) {
                continue;
            }
            String title = batchTitle(type, keys);
            String body = batchBody(keys);
            String dedupe = batchPrefix + event.projectId() + ":" + userId + ":"
                    + event.batchId();
            insert(userId, type, event.projectId(), null, null, event.actorId(), actorName,
                    title, body, truncate(link + keys.get(0), LINK_MAX), dedupe);
        }
    }

    private static String batchTitle(NotificationType type, List<String> keys) {
        if (keys.size() == 1) {
            return type == NotificationType.ASSIGNED
                    ? "指派给你 · " + keys.get(0)
                    : "状态已更新 · " + keys.get(0);
        }
        return type == NotificationType.ASSIGNED
                ? "指派给你 " + keys.size() + " 个工作项"
                : "状态已更新 " + keys.size() + " 个工作项";
    }

    private static String batchBody(List<String> keys) {
        if (keys.size() <= BATCH_BODY_KEYS) {
            return String.join("、", keys);
        }
        String head = String.join("、", keys.subList(0, BATCH_BODY_KEYS));
        return head + " 等 " + keys.size() + " 个";
    }

    // ------------------------------------------------------------------
    // 查询 / 已读 / 删除
    // ------------------------------------------------------------------

    /**
     * 通知列表：status / 项目 / 类型组合过滤，分页。
     */
    public PageResult<NotificationResponse> list(NotificationPageQuery query, long userId) {
        NotificationPageQuery q = normalize(query);
        long total = notificationMapper.countSearch(q, userId);
        List<NotificationResponse> list = total == 0
                ? List.of()
                : notificationMapper.search(q, userId).stream()
                        .map(n -> NotificationResponse.from(n, n.getProjectKey()))
                        .toList();
        return new PageResult<>(list, total, q.getPage(), q.getSize());
    }

    public long unreadCount(long userId) {
        return notificationMapper.countUnread(userId);
    }

    /**
     * 未读数（{@code int} 版）：供响应 DTO 使用，避免被全局 Long→String 规则
     * 序列化成字符串。
     */
    public int unreadCountInt(long userId) {
        return Math.toIntExact(notificationMapper.countUnread(userId));
    }

    /**
     * 标记单条已读（幂等）：不存在 6001，非本人 6002。
     *
     * <p>返回当前记录而不是 void：设计 §4.6 要求 200 响应带当前通知。</p>
     */
    public NotificationResponse markRead(long id, long userId) {
        Notification notification = notificationMapper.selectById(id);
        if (notification == null) {
            throw new NotFoundException(ErrorCode.NOTIFICATION_NOT_FOUND,
                    ErrorCode.NOTIFICATION_NOT_FOUND.message());
        }
        if (!Objects.equals(notification.getUserId(), userId)) {
            throw new ForbiddenException(ErrorCode.NOTIFICATION_NOT_OWNER,
                    ErrorCode.NOTIFICATION_NOT_OWNER.message());
        }
        if (notification.getReadAt() == null) {
            notificationMapper.markRead(id, userId);
            notification = notificationMapper.selectById(id);
        }
        String projectKey = resolveProjectKey(notification.getProjectId());
        return NotificationResponse.from(notification, projectKey);
    }

    /**
     * 全部已读；{@code projectKey} 为空时作用于该用户全部未读。
     *
     * @return 本次更新条数
     */
    public int markAllRead(long userId, String projectKey) {
        String normalized = projectKey == null || projectKey.isBlank()
                ? null : projectKey.trim().toUpperCase(Locale.ROOT);
        return notificationMapper.markAllRead(userId, normalized);
    }

    /**
     * 物理删除（幂等）：不存在直接返回；非本人 6002。
     */
    public void delete(long id, long userId) {
        Notification notification = notificationMapper.selectById(id);
        if (notification == null) {
            return;
        }
        if (!Objects.equals(notification.getUserId(), userId)) {
            throw new ForbiddenException(ErrorCode.NOTIFICATION_NOT_OWNER,
                    ErrorCode.NOTIFICATION_NOT_OWNER.message());
        }
        notificationMapper.deleteByIdAndUser(id, userId);
    }

    // ------------------------------------------------------------------
    // 收件人计算与偏好
    // ------------------------------------------------------------------

    /**
     * 负责人 + 报告人（去重），经统一过滤。
     */
    private Set<Long> responsibleRecipients(WorkItem item, long actorId, long projectId,
            NotificationType type) {
        Set<Long> candidates = new LinkedHashSet<>();
        if (item.getAssigneeId() != null) {
            candidates.add(item.getAssigneeId());
        }
        if (item.getReporterId() != null) {
            candidates.add(item.getReporterId());
        }
        Set<Long> eligible = new LinkedHashSet<>();
        for (long userId : candidates) {
            if (isEligible(userId, actorId, projectId, type)) {
                eligible.add(userId);
            }
        }
        return eligible;
    }

    /**
     * 解析 @ 登录名 → 用户 ID；忽略不存在、停用、非成员、操作人自己。
     *
     * <p>逐个 {@code findByUsername} 点查：单条评论 @ 数量通常 < 10，
     * 走 {@code username_lower} 唯一索引，成本可接受，避免为此扩展 user 端口。</p>
     */
    private Set<Long> resolveMentioned(String body, long actorId, long projectId) {
        Set<String> usernames = mentionParser.parseUsernames(body);
        if (usernames.isEmpty()) {
            return Set.of();
        }
        Set<Long> mentioned = new LinkedHashSet<>();
        for (String username : usernames) {
            UserAuthSnapshot user = userQueryPort.findByUsername(username);
            if (user == null) {
                continue;
            }
            if (isEligible(user.id(), actorId, projectId, NotificationType.MENTIONED)) {
                mentioned.add(user.id());
            }
        }
        return mentioned;
    }

    /**
     * 统一过滤（设计 §4.4）：非操作人、项目成员、账号 ACTIVE、偏好开启。
     */
    private boolean isEligible(long userId, long actorId, long projectId, NotificationType type) {
        if (userId == actorId) {
            return false;
        }
        if (projectMemberMapper.find(projectId, userId) == null) {
            return false;
        }
        UserAuthSnapshot user = userQueryPort.findById(userId);
        if (user == null || !user.active()) {
            return false;
        }
        return preferenceEnabled(userId, type);
    }

    /**
     * 读 {@code user_preference.extra.notifications.<TYPE>}；缺省视为开启。
     * {@code MENTIONED} 恒开（产品决策 §4.7），不查库。
     */
    private boolean preferenceEnabled(long userId, NotificationType type) {
        if (!type.isPreferenceControlled()) {
            return true;
        }
        JsonNode extra = userPreferencePort.getExtra(userId);
        JsonNode value = extra == null ? null
                : extra.path("notifications").path(type.name());
        if (value == null || value.isMissingNode() || value.isNull()) {
            return true;
        }
        return !value.isBoolean() || value.asBoolean();
    }

    // ------------------------------------------------------------------
    // 落库与文案
    // ------------------------------------------------------------------

    private void insert(long userId, NotificationType type, Long projectId, WorkItem item,
            Long commentId, long actorId, String actorName, String title, String body,
            String link, String dedupeKey) {
        Notification n = new Notification();
        n.setUserId(userId);
        n.setType(type.name());
        n.setProjectId(projectId);
        if (item != null) {
            n.setItemId(item.getId());
            n.setItemKey(item.getItemKey());
        }
        n.setCommentId(commentId);
        n.setActorId(actorId);
        n.setActorName(truncate(actorName, 64));
        n.setTitle(truncate(title, TITLE_MAX));
        n.setBody(truncate(body, BODY_MAX));
        n.setLink(truncate(link, LINK_MAX));
        n.setDedupeKey(truncate(dedupeKey, DEDUPE_MAX));
        n.setCreatedAt(OffsetDateTime.now());
        int inserted = notificationMapper.insertIgnore(n);
        if (inserted == 0) {
            log.debug("notification deduped userId={} type={} key={}", userId, type, dedupeKey);
            return;
        }
        // 复用 insertIgnore == 1 作为新通知幂等触发点，独立异步派发邮件通知（STEADTRACK-1）。
        if (notificationMailService != null) {
            notificationMailService.onNotificationCreated(n);
        }
    }

    private String resolveActorName(long actorId, String actorName) {
        if (actorName != null && !actorName.isBlank()) {
            return actorName;
        }
        UserAuthSnapshot actor = userQueryPort.findById(actorId);
        return actor == null ? "有人" : actor.displayName();
    }

    private String resolveStateName(WorkItemDomainEvent event, WorkItem item, long projectId) {
        if (event.newStateName() != null && !event.newStateName().isBlank()) {
            return event.newStateName();
        }
        if (event.newStateId() == null) {
            return null;
        }
        WorkflowState state = workflowStateMapper.findById(event.newStateId(), projectId);
        return state == null ? null : state.getName();
    }

    private String resolveProjectKey(Long projectId) {
        if (projectId == null) {
            return null;
        }
        Project project = projectMapper.findByIdActive(projectId);
        return project == null ? null : project.getKey();
    }

    private static String itemLink(String projectKey, String itemKey) {
        return "/projects/" + projectKey + "/items/" + itemKey;
    }

    /**
     * 归一化查询参数：page ≥ 1，size 1–100，status 只认 unread/all，类型校验后统一大写。
     *
     * <p>非法 page / size 直接 400 + 1001（D-03），与其它列表接口一致；此前是静默夹紧，
     * 会让同一个 {@code page=0} 在不同接口得到不同结果。</p>
     */
    private static NotificationPageQuery normalize(NotificationPageQuery raw) {
        NotificationPageQuery q = raw == null ? new NotificationPageQuery() : raw;
        q.setPage(Paging.page(q.getPage()));
        q.setSize(Paging.size(q.getSize()));
        String status = q.getStatus() == null ? "all" : q.getStatus().trim().toLowerCase(Locale.ROOT);
        boolean unread = "unread".equals(status);
        q.setStatus(unread ? "unread" : "all");
        q.setUnreadOnly(unread);
        q.setLimit(q.getSize());
        q.setOffset((long) (q.getPage() - 1) * q.getSize());
        if (q.getProjectKey() != null) {
            String key = q.getProjectKey().trim();
            q.setProjectKey(key.isEmpty() ? null : key.toUpperCase(Locale.ROOT));
        }
        q.setTypes(normalizeTypes(q.getTypes()));
        return q;
    }

    private static List<String> normalizeTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        // 同时支持数组与逗号分隔的单个值（controller 可能传 "A,B"）。
        List<String> split = new ArrayList<>();
        for (String value : raw) {
            if (value == null) {
                continue;
            }
            for (String part : value.split(",")) {
                if (!part.isBlank()) {
                    split.add(part.trim());
                }
            }
        }
        if (split.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String value : split) {
            unique.add(NotificationType.parse(value).name());
        }
        return List.copyOf(unique);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
