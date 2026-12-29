// SPDX-License-Identifier: MIT
package com.steadtrack.ai.integration;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.Stage;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiAuditService;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseLifecycleListener;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * AI 自动化模块与联合迭代发布内核的生命周期双向回调适配器。
 *
 * <p>监听 {@link ReleaseLifecycleListener} 领域事件：</p>
 * <ul>
 *   <li>发布成功（{@link PublishedEvent}）：批量将所有成员工作项流转至项目默认 {@code done}
 *       状态、写入含 {@code JI-key / releaseTag / releaseCommitSha / artifactRef} 的评论与审计事件，
 *       并在事务提交后（{@code afterCommit}）异步调用 GitLab 网关关闭对应原单任务遗留 MR，
 *       避免持 DB 事务锁等待外部 HTTP；</li>
 *   <li>整体回滚（{@link RolledBackEvent}）：批量记录回滚审计事件与评论，将已关闭工作项
 *       重新打开并打上 {@code 已回滚} 标签；</li>
 *   <li>成员冲突/失效/源分支更新（{@link MemberStateEvent}）：在独立新事务
 *       （{@code PROPAGATION_REQUIRES_NEW}）中记录事件、评论与通知，确保回调偶发失败
 *       绝不污染外层发布编排主事务；</li>
 *   <li>所有 {@code work_item_event.field} 严格控制在数据库 {@code varchar(32)} 限制内。</li>
 * </ul>
 */
@Component
public class AiReleaseLifecycleAdapter implements ReleaseLifecycleListener {

    private static final Logger log = LoggerFactory.getLogger(AiReleaseLifecycleAdapter.class);
    static final String ROLLBACK_LABEL = "已回滚";
    static final int WORK_ITEM_EVENT_FIELD_MAX_LENGTH = 32;

    static final String FIELD_PUBLISHED = "ji_published";
    static final String FIELD_ROLLED_BACK = "ji_rolled_back";
    static final String FIELD_MEMBER_CONFLICT = "ji_member_conflict";
    static final String FIELD_MEMBER_INVALIDATED = "ji_member_invalidated";
    static final String FIELD_SOURCE_UPDATED = "ji_source_updated";
    static final String FIELD_MEMBER_UPDATED = "ji_member_updated";

    private static final int OPTIMISTIC_RETRY_LIMIT = 3;

    private final AiRepository repository;
    private final AiAuditService auditService;
    private final WorkItemMapper workItemMapper;
    private final WorkflowStateMapper workflowStateMapper;
    private final ProjectMapper projectMapper;
    private final ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider;
    private final JointIterationRepository jointIterationRepository;
    private final TransactionTemplate requiresNewTxTemplate;

    /** 兼容无事务管理器注入的构造器（供单元测试使用）。 */
    public AiReleaseLifecycleAdapter(
            AiRepository repository,
            AiAuditService auditService,
            WorkItemMapper workItemMapper,
            WorkflowStateMapper workflowStateMapper,
            ProjectMapper projectMapper,
            ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider,
            @Nullable JointIterationRepository jointIterationRepository) {
        this(repository, auditService, workItemMapper, workflowStateMapper, projectMapper,
                gitLabGatewayProvider, jointIterationRepository, null);
    }

    @Autowired
    public AiReleaseLifecycleAdapter(
            AiRepository repository,
            AiAuditService auditService,
            WorkItemMapper workItemMapper,
            WorkflowStateMapper workflowStateMapper,
            ProjectMapper projectMapper,
            ObjectProvider<ReleaseGitLabGateway> gitLabGatewayProvider,
            @Nullable JointIterationRepository jointIterationRepository,
            @Nullable PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.auditService = auditService;
        this.workItemMapper = workItemMapper;
        this.workflowStateMapper = workflowStateMapper;
        this.projectMapper = projectMapper;
        this.gitLabGatewayProvider = gitLabGatewayProvider;
        this.jointIterationRepository = jointIterationRepository;
        if (transactionManager != null) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTxTemplate = template;
        } else {
            this.requiresNewTxTemplate = null;
        }
    }

    @Override
    public void onJointIterationPublished(PublishedEvent event) {
        if (event == null || event.workItemIds() == null || event.workItemIds().isEmpty()) {
            return;
        }
        Project project = projectMapper.findByIdActive(event.projectId());
        WorkflowState doneState = workflowStateMapper.findDefaultDoneState(event.projectId());
        long actorId = resolveActorId(event.publishedBy(), project);
        ReleaseGitLabGateway gitLabGateway =
                gitLabGatewayProvider == null ? null : gitLabGatewayProvider.getIfAvailable();

        List<MrCloseTarget> mrCloseTargets = new ArrayList<>();
        Set<Long> uniqueIds = new LinkedHashSet<>(event.workItemIds());
        for (Long itemId : uniqueIds) {
            if (itemId == null) {
                continue;
            }
            try {
                handlePublishedMember(event, project, doneState, actorId, gitLabGateway,
                        itemId, mrCloseTargets);
            } catch (RuntimeException ex) {
                log.warn("failed to handle published lifecycle callback jiKey={} itemId={} err={}",
                        event.jointIterationKey(), itemId, ex.getMessage(), ex);
            }
        }

        if (gitLabGateway != null && !mrCloseTargets.isEmpty()) {
            Runnable closeTask = () -> closeLegacyMergeRequestsAfterCommit(
                    event, gitLabGateway, mrCloseTargets);
            runAfterCommit(closeTask);
        }
    }

    @Override
    public void onJointIterationRolledBack(RolledBackEvent event) {
        if (event == null || event.workItemIds() == null || event.workItemIds().isEmpty()) {
            return;
        }
        Project project = projectMapper.findByIdActive(event.projectId());
        WorkflowState reopenState = resolveReopenState(event.projectId());
        long actorId = resolveActorId(event.rolledBackBy(), project);

        Set<Long> uniqueIds = new LinkedHashSet<>(event.workItemIds());
        for (Long itemId : uniqueIds) {
            if (itemId == null) {
                continue;
            }
            try {
                handleRolledBackMember(event, project, reopenState, actorId, itemId);
            } catch (RuntimeException ex) {
                log.warn("failed to handle rollback lifecycle callback jiKey={} itemId={} err={}",
                        event.jointIterationKey(), itemId, ex.getMessage(), ex);
            }
        }
    }

    @Override
    public void onMemberConflictOrUpdated(MemberStateEvent event) {
        if (event == null || event.workItemId() <= 0) {
            return;
        }
        // 在活跃事务内推迟至 afterCommit 后再开 PROPAGATION_REQUIRES_NEW 独立事务执行，
        // 避免与外层事务持有的 work_item 行锁发生跨事务自死锁，同时确保回调失败绝不污染主事务。
        runAfterCommit(() -> executeMemberConflictOrUpdatedInNewTx(event));
    }

    private void executeMemberConflictOrUpdatedInNewTx(MemberStateEvent event) {
        try {
            if (requiresNewTxTemplate != null) {
                requiresNewTxTemplate.executeWithoutResult(
                        status -> doHandleMemberConflictOrUpdated(event));
            } else {
                doHandleMemberConflictOrUpdated(event);
            }
        } catch (RuntimeException ex) {
            log.warn("failed to handle member state callback jiKey={} itemId={} err={}",
                    event.jointIterationKey(), event.workItemId(), ex.getMessage(), ex);
        }
    }

    private void doHandleMemberConflictOrUpdated(MemberStateEvent event) {
        WorkItem item = workItemMapper.findByIdIncludingDeleted(event.workItemId());
        if (item == null || item.getDeletedAt() != null) {
            return;
        }
        Project project = projectMapper.findByIdActive(event.projectId());
        long actorId = resolveActorId(null, project);
        MemberStatus status = event.memberStatus();
        String field = safeEventField(switch (status) {
            case CONFLICT -> FIELD_MEMBER_CONFLICT;
            case INVALIDATED -> FIELD_MEMBER_INVALIDATED;
            case SOURCE_UPDATED -> FIELD_SOURCE_UPDATED;
            case null -> FIELD_MEMBER_UPDATED;
            default -> FIELD_MEMBER_UPDATED;
        });
        String eventValue = event.jointIterationKey() + " r" + event.revision()
                + (status == null ? "" : " " + status.name());
        auditService.appendWorkItemEvent(item.getId(), field, null, eventValue, actorId);

        StringBuilder comment = new StringBuilder();
        comment.append("联合迭代 ").append(safeText(event.jointIterationKey()))
                .append("（r").append(event.revision()).append("）状态更新：")
                .append(status == null ? "UPDATED" : status.name());
        if (event.detail() != null && !event.detail().isBlank()) {
            comment.append("\n详情：").append(event.detail().trim());
        }
        if (event.conflictFiles() != null && !event.conflictFiles().isEmpty()) {
            comment.append("\n冲突文件：").append(String.join(", ", event.conflictFiles()));
        }
        if (event.latestSourceSha() != null && !event.latestSourceSha().isBlank()) {
            comment.append("\n最新源分支提交：").append(event.latestSourceSha().trim());
        }
        auditService.addComment(item.getId(), actorId, comment.toString());

        if (project != null && (status == MemberStatus.CONFLICT
                || status == MemberStatus.INVALIDATED
                || status == MemberStatus.SOURCE_UPDATED)) {
            String title = switch (status) {
                case CONFLICT -> "联合迭代冲突提醒：" + item.getItemKey();
                case INVALIDATED -> "联合迭代解决失效提醒：" + item.getItemKey();
                case SOURCE_UPDATED -> "联合迭代源分支更新提醒：" + item.getItemKey();
                default -> "联合迭代成员更新：" + item.getItemKey();
            };
            String dedupe = AiAuditService.dedupeKey("ai:ji-member",
                    event.jointIterationId(), event.revision(), item.getId(), status.name());
            auditService.notifyJobStakeholders(project, item, actorId, dedupe, title,
                    comment.toString());
        }
    }

    private void handlePublishedMember(PublishedEvent event, Project project, WorkflowState doneState,
            long actorId, ReleaseGitLabGateway gitLabGateway, long itemId,
            List<MrCloseTarget> mrCloseTargets) {
        WorkItem item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null || item.getDeletedAt() != null) {
            return;
        }
        if (doneState != null) {
            transitionItemState(event.projectId(), item, doneState.getId(), true, actorId, false);
        }
        String eventSummary = event.jointIterationKey()
                + " tag=" + safeText(event.releaseTag())
                + " sha=" + shortSha(event.releaseCommitSha());
        auditService.appendWorkItemEvent(itemId, safeEventField(FIELD_PUBLISHED), null,
                eventSummary, actorId);

        StringBuilder comment = new StringBuilder();
        comment.append("联合迭代 ").append(safeText(event.jointIterationKey()))
                .append("（r").append(event.frozenRevision()).append("）已发布完成，工作项已收口为已完成。")
                .append("\n发布标签：").append(safeText(event.releaseTag()))
                .append("\n发布提交：").append(safeText(event.releaseCommitSha()))
                .append("\n目标基线：").append(safeText(event.baseRef()));
        if (event.releaseArtifactRef() != null && !event.releaseArtifactRef().isBlank()) {
            comment.append("\n制品引用：").append(event.releaseArtifactRef().trim());
        }
        auditService.addComment(itemId, actorId, comment.toString());

        if (project != null) {
            auditService.notifyJobStakeholders(project, item, actorId,
                    AiAuditService.dedupeKey("ai:ji-published", event.snapshotId(), itemId),
                    "联合迭代已发布：" + item.getItemKey() + "（" + event.jointIterationKey() + "）",
                    comment.toString());
        }

        if (gitLabGateway != null) {
            String sourceBranch = resolveSingleTaskBranch(event, item);
            String targetBranch = event.baseRef() == null || event.baseRef().isBlank()
                    ? "main" : event.baseRef().trim();
            mrCloseTargets.add(new MrCloseTarget(item.getItemKey(), sourceBranch, targetBranch));
        }
    }

    private void handleRolledBackMember(RolledBackEvent event, Project project,
            WorkflowState reopenState, long actorId, long itemId) {
        WorkItem item = workItemMapper.findByIdIncludingDeleted(itemId);
        if (item == null || item.getDeletedAt() != null) {
            return;
        }
        if (reopenState != null && isDoneState(event.projectId(), item.getStateId())) {
            transitionItemState(event.projectId(), item, reopenState.getId(), false, actorId,
                    false);
        }
        repository.appendWorkItemLabel(itemId, ROLLBACK_LABEL);

        String mode = event.rollbackMode() == null ? "STANDARD_REVERT" : event.rollbackMode().name();
        String eventSummary = event.jointIterationKey() + " mode=" + mode
                + (event.rollbackTag() == null ? "" : " tag=" + event.rollbackTag());
        auditService.appendWorkItemEvent(itemId, safeEventField(FIELD_ROLLED_BACK), null,
                eventSummary, actorId);

        StringBuilder comment = new StringBuilder();
        comment.append("联合迭代 ").append(safeText(event.jointIterationKey()))
                .append(" 已执行整体回滚，工作项已重新打开并标记「").append(ROLLBACK_LABEL).append("」。")
                .append("\n回滚模式：").append(mode)
                .append("\n目标基线：").append(safeText(event.baseRef()));
        if (event.rollbackCommitSha() != null && !event.rollbackCommitSha().isBlank()) {
            comment.append("\n回滚提交：").append(event.rollbackCommitSha().trim());
        }
        if (event.rollbackTag() != null && !event.rollbackTag().isBlank()) {
            comment.append("\n回滚标签：").append(event.rollbackTag().trim());
        }
        if (event.rollbackArtifactRef() != null && !event.rollbackArtifactRef().isBlank()) {
            comment.append("\n回滚后制品：").append(event.rollbackArtifactRef().trim());
        }
        if (event.reason() != null && !event.reason().isBlank()) {
            comment.append("\n回滚原因：").append(event.reason().trim());
        }
        auditService.addComment(itemId, actorId, comment.toString());

        if (project != null) {
            auditService.notifyJobStakeholders(project, item, actorId,
                    AiAuditService.dedupeKey("ai:ji-rollback", event.snapshotId(), itemId),
                    "联合迭代已整体回滚：" + item.getItemKey() + "（" + event.jointIterationKey() + "）",
                    comment.toString());
        }
    }

    private void closeLegacyMergeRequestsAfterCommit(PublishedEvent event,
            ReleaseGitLabGateway gitLabGateway, List<MrCloseTarget> targets) {
        for (MrCloseTarget target : targets) {
            closeSingleItemMergeRequestSafely(event, target, gitLabGateway);
        }
    }

    private void closeSingleItemMergeRequestSafely(PublishedEvent event, MrCloseTarget target,
            ReleaseGitLabGateway gitLabGateway) {
        try {
            ReleaseGitLabGateway.MrInfo mr = gitLabGateway.findMergeRequest(
                    event.projectId(), target.sourceBranch(), target.targetBranch());
            if (mr == null) {
                return;
            }
            if ("closed".equalsIgnoreCase(mr.state()) || "merged".equalsIgnoreCase(mr.state())) {
                return;
            }
            String note = "联合迭代 " + safeText(event.jointIterationKey())
                    + " 已原子发布（releaseTag=" + safeText(event.releaseTag())
                    + ", releaseCommitSha=" + shortSha(event.releaseCommitSha())
                    + "），自动关闭原单任务 MR。";
            gitLabGateway.closeMergeRequest(event.projectId(), mr.iid(), note);
            log.info("closed single-item MR after joint iteration publish: jiKey={} itemKey={} "
                    + "mrIid={} branch={}", event.jointIterationKey(), target.itemKey(),
                    mr.iid(), target.sourceBranch());
        } catch (RuntimeException ex) {
            log.warn("failed to close legacy single-item MR: jiKey={} itemKey={} branch={} err={}",
                    event.jointIterationKey(), target.itemKey(), target.sourceBranch(),
                    ex.getMessage());
        }
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }

    private String resolveSingleTaskBranch(PublishedEvent event, WorkItem item) {
        if (jointIterationRepository != null) {
            Optional<ManifestRevision> revOpt = jointIterationRepository.findRevision(
                    event.jointIterationId(), event.frozenRevision());
            if (revOpt.isPresent()) {
                List<JointIterationMember> members =
                        jointIterationRepository.listMembersByRevision(revOpt.get().getId());
                if (members != null) {
                    for (JointIterationMember member : members) {
                        if (member != null && member.getWorkItemId() == item.getId()
                                && member.getSourceBranch() != null
                                && !member.getSourceBranch().isBlank()) {
                            return member.getSourceBranch().trim();
                        }
                    }
                }
            }
        }
        Map<Stage, Job> latestByStage = repository.findLatestJobByStage(item.getId());
        if (latestByStage != null) {
            for (Stage stage : List.of(Stage.ACCEPTANCE, Stage.TESTING, Stage.CODING)) {
                Job stageJob = latestByStage.get(stage);
                if (stageJob != null) {
                    String branch = stageJob.payloadString("branch");
                    if (branch != null && !branch.isBlank()) {
                        return branch.trim();
                    }
                }
            }
        }
        return "agent/" + item.getItemKey();
    }

    private WorkflowState resolveReopenState(long projectId) {
        WorkflowState doing = workflowStateMapper.findDefaultDoingState(projectId, null);
        if (doing != null) {
            return doing;
        }
        return workflowStateMapper.findDefaultTodoState(projectId);
    }

    private boolean isDoneState(long projectId, Long stateId) {
        if (stateId == null) {
            return false;
        }
        WorkflowState current = workflowStateMapper.findById(stateId, projectId);
        return current != null && "done".equalsIgnoreCase(current.getCategory());
    }

    private void transitionItemState(long projectId, WorkItem item, long targetStateId,
            boolean newStateDone, long actorId, boolean skipIfAlreadyDone) {
        if (targetStateId <= 0) {
            return;
        }
        for (int attempt = 0; attempt < OPTIMISTIC_RETRY_LIMIT; attempt++) {
            WorkItem fresh = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (fresh == null || fresh.getDeletedAt() != null) {
                return;
            }
            if (Objects.equals(fresh.getStateId(), targetStateId)) {
                return;
            }
            if (skipIfAlreadyDone && isDoneState(projectId, fresh.getStateId())) {
                return;
            }
            long expectedVersion = fresh.getVersion() == null ? 0L : fresh.getVersion();
            int updated = workItemMapper.updateStateWithVersion(
                    fresh.getId(), expectedVersion, targetStateId, newStateDone);
            if (updated > 0) {
                String oldVal = fresh.getStateId() == null ? null : String.valueOf(fresh.getStateId());
                auditService.appendWorkItemEvent(fresh.getId(), "state_id", oldVal,
                        String.valueOf(targetStateId), actorId);
                return;
            }
        }
        log.warn("work item state transition skipped after conflicts itemId={} targetStateId={}",
                item.getId(), targetStateId);
    }

    static String safeEventField(String field) {
        if (field == null) {
            return FIELD_MEMBER_UPDATED;
        }
        String trimmed = field.trim();
        return trimmed.length() <= WORK_ITEM_EVENT_FIELD_MAX_LENGTH
                ? trimmed
                : trimmed.substring(0, WORK_ITEM_EVENT_FIELD_MAX_LENGTH);
    }

    private static long resolveActorId(Long actorId, Project project) {
        if (actorId != null && actorId > 0) {
            return actorId;
        }
        if (project != null && project.getOwnerId() != null && project.getOwnerId() > 0) {
            return project.getOwnerId();
        }
        return 1L;
    }

    private static String safeText(String value) {
        return value == null ? "" : value.trim();
    }

    private static String shortSha(String sha) {
        if (sha == null || sha.isBlank()) {
            return "";
        }
        String trimmed = sha.trim();
        return trimmed.length() <= 12 ? trimmed : trimmed.substring(0, 12);
    }

    private record MrCloseTarget(String itemKey, String sourceBranch, String targetBranch) {
    }
}
