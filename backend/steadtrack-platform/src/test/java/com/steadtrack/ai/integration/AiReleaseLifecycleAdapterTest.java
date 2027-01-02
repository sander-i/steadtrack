package com.steadtrack.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.service.AiAuditService;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.release.domain.ReleaseEnums.MemberStatus;
import com.steadtrack.release.domain.ReleaseEnums.RollbackMode;
import com.steadtrack.release.domain.ReleaseModels.JointIterationMember;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.repository.JointIterationRepository;
import com.steadtrack.release.spi.ReleaseGitLabGateway;
import com.steadtrack.release.spi.ReleaseGitLabGateway.MrInfo;
import com.steadtrack.release.spi.ReleaseLifecycleListener.MemberStateEvent;
import com.steadtrack.release.spi.ReleaseLifecycleListener.PublishedEvent;
import com.steadtrack.release.spi.ReleaseLifecycleListener.RolledBackEvent;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.repository.WorkItemMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link AiReleaseLifecycleAdapter} 单元测试：验证发布收口、关原单任务 MR、整体回滚重开+打标签及成员通知。
 */
class AiReleaseLifecycleAdapterTest {

    private AiRepository repository;
    private AiAuditService auditService;
    private WorkItemMapper workItemMapper;
    private WorkflowStateMapper workflowStateMapper;
    private ProjectMapper projectMapper;
    private ReleaseGitLabGateway gitLabGateway;
    private JointIterationRepository jointIterationRepository;
    private AiReleaseLifecycleAdapter adapter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(AiRepository.class);
        auditService = mock(AiAuditService.class);
        workItemMapper = mock(WorkItemMapper.class);
        workflowStateMapper = mock(WorkflowStateMapper.class);
        projectMapper = mock(ProjectMapper.class);
        gitLabGateway = mock(ReleaseGitLabGateway.class);
        jointIterationRepository = mock(JointIterationRepository.class);

        ObjectProvider<ReleaseGitLabGateway> gatewayProvider = mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(gitLabGateway);

        adapter = new AiReleaseLifecycleAdapter(
                repository,
                auditService,
                workItemMapper,
                workflowStateMapper,
                projectMapper,
                gatewayProvider,
                jointIterationRepository);
    }

    @Test
    void onJointIterationPublished_transitionsMembersToDoneAndClosesLegacyMr() {
        long projectId = 10L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(1L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);

        WorkflowState doneState = state(104L, projectId, "done", "已完成");
        when(workflowStateMapper.findDefaultDoneState(projectId)).thenReturn(doneState);

        WorkItem item1 = item(1001L, projectId, "STEADTRACK-101", 102L, 3L);
        WorkItem item2 = item(1002L, projectId, "STEADTRACK-102", 103L, 5L);
        when(workItemMapper.findByIdIncludingDeleted(1001L)).thenReturn(item1);
        when(workItemMapper.findByIdIncludingDeleted(1002L)).thenReturn(item2);
        when(workItemMapper.updateStateWithVersion(1001L, 3L, 104L, true)).thenReturn(1);
        when(workItemMapper.updateStateWithVersion(1002L, 5L, 104L, true)).thenReturn(1);

        JointIterationMember m1 = new JointIterationMember();
        m1.setWorkItemId(1001L);
        m1.setSourceBranch("agent/STEADTRACK-101");
        JointIterationMember m2 = new JointIterationMember();
        m2.setWorkItemId(1002L);
        m2.setSourceBranch("feat/STEADTRACK-102-manual");
        ManifestRevision rev = new ManifestRevision();
        rev.setId(550L);
        rev.setJointIterationId(55L);
        rev.setRevision(2);
        when(jointIterationRepository.findRevision(55L, 2)).thenReturn(Optional.of(rev));
        when(jointIterationRepository.listMembersByRevision(550L)).thenReturn(List.of(m1, m2));

        when(gitLabGateway.findMergeRequest(projectId, "agent/STEADTRACK-101", "main"))
                .thenReturn(new MrInfo(77L, "https://gitlab.example.com/mr/77", "opened",
                        "agent/STEADTRACK-101", "main", "a".repeat(40), false, "mergeable"));
        when(gitLabGateway.findMergeRequest(projectId, "feat/STEADTRACK-102-manual", "main"))
                .thenReturn(new MrInfo(88L, "https://gitlab.example.com/mr/88", "merged",
                        "feat/STEADTRACK-102-manual", "main", "b".repeat(40), false, "merged"));

        PublishedEvent event = new PublishedEvent(
                900L, 55L, "JI-55", projectId, "STEADTRACK", 2, "main",
                "c".repeat(40), "d".repeat(40), "release/JI-55-r2",
                "registry.example.com/steadtrack:JI-55-r2", List.of(1001L, 1002L), 7L,
                OffsetDateTime.now());

        adapter.onJointIterationPublished(event);

        verify(workItemMapper).updateStateWithVersion(1001L, 3L, 104L, true);
        verify(workItemMapper).updateStateWithVersion(1002L, 5L, 104L, true);
        verify(auditService).appendWorkItemEvent(1001L, "state_id", "102", "104", 7L);
        verify(auditService).appendWorkItemEvent(1002L, "state_id", "103", "104", 7L);
        verify(auditService).appendWorkItemEvent(eq(1001L), eq("ji_published"),
                eq(null), contains("JI-55"), eq(7L));
        verify(auditService).appendWorkItemEvent(eq(1002L), eq("ji_published"),
                eq(null), contains("JI-55"), eq(7L));

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(auditService).addComment(eq(1001L), eq(7L), commentCaptor.capture());
        assertThat(commentCaptor.getValue())
                .contains("JI-55")
                .contains("release/JI-55-r2")
                .contains("c".repeat(40))
                .contains("registry.example.com/steadtrack:JI-55-r2");

        verify(gitLabGateway).closeMergeRequest(eq(projectId), eq(77L), contains("JI-55"));
        verify(gitLabGateway, never()).closeMergeRequest(eq(projectId), eq(88L), anyString());
    }

    @Test
    void onJointIterationPublished_isolatesMemberMrErrorFromOtherMembers() {
        long projectId = 11L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(1L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);
        when(workflowStateMapper.findDefaultDoneState(projectId))
                .thenReturn(state(204L, projectId, "done", "已完成"));

        when(workItemMapper.findByIdIncludingDeleted(2001L))
                .thenReturn(item(2001L, projectId, "STEADTRACK-201", 201L, 1L));
        when(workItemMapper.findByIdIncludingDeleted(2002L))
                .thenReturn(item(2002L, projectId, "STEADTRACK-202", 201L, 1L));
        when(workItemMapper.updateStateWithVersion(anyLong(), anyLong(), eq(204L), eq(true)))
                .thenReturn(1);
        when(jointIterationRepository.findRevision(56L, 1)).thenReturn(Optional.empty());
        when(repository.findLatestJobByStage(anyLong())).thenReturn(Map.of());
        when(gitLabGateway.findMergeRequest(projectId, "agent/STEADTRACK-201", "main"))
                .thenThrow(new RuntimeException("gitlab timeout"));
        when(gitLabGateway.findMergeRequest(projectId, "agent/STEADTRACK-202", "main"))
                .thenReturn(new MrInfo(99L, "https://gitlab.example.com/mr/99", "opened",
                        "agent/STEADTRACK-202", "main", "e".repeat(40), false, "mergeable"));

        PublishedEvent event = new PublishedEvent(
                901L, 56L, "JI-56", projectId, "STEADTRACK", 1, "main",
                "f".repeat(40), "a".repeat(40), "release/JI-56-r1",
                null, List.of(2001L, 2002L), 8L, OffsetDateTime.now());

        adapter.onJointIterationPublished(event);

        verify(workItemMapper).updateStateWithVersion(2002L, 1L, 204L, true);
        verify(gitLabGateway).closeMergeRequest(eq(projectId), eq(99L), contains("JI-56"));
    }

    @Test
    void onJointIterationRolledBack_reopensDoneItemAddsLabelAndComment() {
        long projectId = 12L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(1L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);

        WorkflowState doingState = state(302L, projectId, "doing", "进行中");
        WorkflowState doneState = state(304L, projectId, "done", "已完成");
        when(workflowStateMapper.findDefaultDoingState(projectId, null)).thenReturn(doingState);
        when(workflowStateMapper.findById(304L, projectId)).thenReturn(doneState);
        when(workflowStateMapper.findById(302L, projectId)).thenReturn(doingState);

        WorkItem doneItem = item(3001L, projectId, "STEADTRACK-301", 304L, 2L);
        WorkItem activeItem = item(3002L, projectId, "STEADTRACK-302", 302L, 4L);
        when(workItemMapper.findByIdIncludingDeleted(3001L)).thenReturn(doneItem);
        when(workItemMapper.findByIdIncludingDeleted(3002L)).thenReturn(activeItem);
        when(workItemMapper.updateStateWithVersion(3001L, 2L, 302L, false)).thenReturn(1);

        RolledBackEvent event = new RolledBackEvent(
                902L, 57L, "JI-57", projectId, "STEADTRACK", "main",
                RollbackMode.STANDARD_REVERT, "1".repeat(40), "rollback/JI-57",
                "registry.example.com/steadtrack:prev-stable", "线上健康检查失败",
                List.of(3001L, 3002L), 9L, OffsetDateTime.now());

        adapter.onJointIterationRolledBack(event);

        verify(workItemMapper).updateStateWithVersion(3001L, 2L, 302L, false);
        verify(workItemMapper, never()).updateStateWithVersion(eq(3002L), anyLong(), anyLong(), anyBoolean());
        verify(repository).appendWorkItemLabel(3001L, AiReleaseLifecycleAdapter.ROLLBACK_LABEL);
        verify(repository).appendWorkItemLabel(3002L, AiReleaseLifecycleAdapter.ROLLBACK_LABEL);
        verify(auditService).appendWorkItemEvent(3001L, "state_id", "304", "302", 9L);
        verify(auditService).appendWorkItemEvent(eq(3001L), eq("ji_rolled_back"),
                eq(null), contains("JI-57"), eq(9L));

        ArgumentCaptor<String> commentCaptor = ArgumentCaptor.forClass(String.class);
        verify(auditService).addComment(eq(3001L), eq(9L), commentCaptor.capture());
        assertThat(commentCaptor.getValue())
                .contains("JI-57")
                .contains("已回滚")
                .contains("rollback/JI-57")
                .contains("线上健康检查失败");
    }

    @Test
    void onMemberConflictOrUpdated_recordsEventCommentAndNotification() {
        long projectId = 13L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(2L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);
        WorkItem item = item(4001L, projectId, "STEADTRACK-401", 401L, 1L);
        when(workItemMapper.findByIdIncludingDeleted(4001L)).thenReturn(item);

        MemberStateEvent conflictEvent = new MemberStateEvent(
                58L, "JI-58", projectId, 3, 4001L, "STEADTRACK-401",
                MemberStatus.CONFLICT, List.of("src/App.java"), null, "存在文件合并冲突");
        adapter.onMemberConflictOrUpdated(conflictEvent);

        verify(auditService).appendWorkItemEvent(4001L, "ji_member_conflict",
                null, "JI-58 r3 CONFLICT", 2L);
        verify(auditService).addComment(eq(4001L), eq(2L), contains("src/App.java"));
        verify(auditService).notifyJobStakeholders(eq(project), eq(item), eq(2L),
                any(), contains("冲突提醒"), anyString());

        MemberStateEvent sourceUpdatedEvent = new MemberStateEvent(
                58L, "JI-58", projectId, 3, 4001L, "STEADTRACK-401",
                MemberStatus.SOURCE_UPDATED, List.of(), "9".repeat(40), "源分支已产生新提交");
        adapter.onMemberConflictOrUpdated(sourceUpdatedEvent);

        verify(auditService).appendWorkItemEvent(4001L, "ji_source_updated",
                null, "JI-58 r3 SOURCE_UPDATED", 2L);
        verify(auditService).addComment(eq(4001L), eq(2L), contains("9".repeat(40)));
    }

    @Test
    void workItemEventFieldNamesStrictlyFitVarchar32Limit() {
        List<String> fields = List.of(
                AiReleaseLifecycleAdapter.FIELD_PUBLISHED,
                AiReleaseLifecycleAdapter.FIELD_ROLLED_BACK,
                AiReleaseLifecycleAdapter.FIELD_MEMBER_CONFLICT,
                AiReleaseLifecycleAdapter.FIELD_MEMBER_INVALIDATED,
                AiReleaseLifecycleAdapter.FIELD_SOURCE_UPDATED,
                AiReleaseLifecycleAdapter.FIELD_MEMBER_UPDATED);
        assertThat(fields).allSatisfy(f ->
                assertThat(f.length()).isLessThanOrEqualTo(
                        AiReleaseLifecycleAdapter.WORK_ITEM_EVENT_FIELD_MAX_LENGTH));

        long projectId = 14L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(3L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);
        WorkItem item = item(4002L, projectId, "STEADTRACK-402", 401L, 1L);
        when(workItemMapper.findByIdIncludingDeleted(4002L)).thenReturn(item);

        adapter.onMemberConflictOrUpdated(new MemberStateEvent(
                59L, "JI-59", projectId, 1, 4002L, "STEADTRACK-402",
                MemberStatus.INVALIDATED, List.of(), null, "基线或契约失效"));

        ArgumentCaptor<String> fieldCaptor = ArgumentCaptor.forClass(String.class);
        verify(auditService).appendWorkItemEvent(eq(4002L), fieldCaptor.capture(),
                eq(null), eq("JI-59 r1 INVALIDATED"), eq(3L));
        assertThat(fieldCaptor.getValue())
                .isEqualTo("ji_member_invalidated")
                .hasSizeLessThanOrEqualTo(32);
    }

    @Test
    @SuppressWarnings("unchecked")
    void onMemberConflictOrUpdated_usesRequiresNewTransactionAndIsolatesExceptions() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = new SimpleTransactionStatus();
        when(txManager.getTransaction(any())).thenReturn(txStatus);

        ObjectProvider<ReleaseGitLabGateway> gatewayProvider = mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(gitLabGateway);
        AiReleaseLifecycleAdapter txAdapter = new AiReleaseLifecycleAdapter(
                repository, auditService, workItemMapper, workflowStateMapper, projectMapper,
                gatewayProvider, jointIterationRepository, txManager);

        long projectId = 15L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(4L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(4003L))
                .thenReturn(item(4003L, projectId, "STEADTRACK-403", 401L, 1L));
        doThrow(new RuntimeException("simulated db error"))
                .when(auditService)
                .appendWorkItemEvent(eq(4003L), anyString(), any(), anyString(), eq(4L));

        MemberStateEvent invalidated = new MemberStateEvent(
                60L, "JI-60", projectId, 2, 4003L, "STEADTRACK-403",
                MemberStatus.INVALIDATED, List.of(), null, "失效测试");

        // 即使事件写入抛出异常，外层调用也不得抛出异常（防止将外层主事务标为 rollback-only）
        txAdapter.onMemberConflictOrUpdated(invalidated);

        ArgumentCaptor<TransactionDefinition> defCaptor =
                ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(txManager).getTransaction(defCaptor.capture());
        assertThat(defCaptor.getValue().getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        verify(txManager).rollback(txStatus);
        verify(txManager, never()).commit(txStatus);
    }

    @Test
    void onJointIterationPublished_defersGitLabCloseUntilAfterTransactionCommit() {
        long projectId = 16L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(5L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);
        when(workflowStateMapper.findDefaultDoneState(projectId))
                .thenReturn(state(604L, projectId, "done", "已完成"));
        when(workItemMapper.findByIdIncludingDeleted(5001L))
                .thenReturn(item(5001L, projectId, "STEADTRACK-501", 602L, 1L));
        when(workItemMapper.updateStateWithVersion(5001L, 1L, 604L, true)).thenReturn(1);

        JointIterationMember m = new JointIterationMember();
        m.setWorkItemId(5001L);
        m.setSourceBranch("agent/STEADTRACK-501");
        ManifestRevision rev = new ManifestRevision();
        rev.setId(610L);
        rev.setJointIterationId(61L);
        rev.setRevision(1);
        when(jointIterationRepository.findRevision(61L, 1)).thenReturn(Optional.of(rev));
        when(jointIterationRepository.listMembersByRevision(610L)).thenReturn(List.of(m));
        when(gitLabGateway.findMergeRequest(projectId, "agent/STEADTRACK-501", "main"))
                .thenReturn(new MrInfo(188L, "https://gitlab.example.com/mr/188", "opened",
                        "agent/STEADTRACK-501", "main", "a".repeat(40), false, "mergeable"));

        PublishedEvent event = new PublishedEvent(
                910L, 61L, "JI-61", projectId, "STEADTRACK", 1, "main",
                "c".repeat(40), "d".repeat(40), "release/JI-61-r1",
                "registry.example.com/steadtrack:JI-61-r1", List.of(5001L), 10L, OffsetDateTime.now());

        TransactionSynchronizationManager.initSynchronization();
        try {
            adapter.onJointIterationPublished(event);

            // 事务提交前已完成数据库流转与事件写入，但不得触发 GitLab 外部 HTTP 调用
            verify(workItemMapper).updateStateWithVersion(5001L, 1L, 604L, true);
            verify(gitLabGateway, never()).findMergeRequest(anyLong(), anyString(), anyString());
            verify(gitLabGateway, never()).closeMergeRequest(anyLong(), anyLong(), anyString());

            List<TransactionSynchronization> syncs =
                    TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).isNotEmpty();
            syncs.forEach(TransactionSynchronization::afterCommit);

            InOrder order = inOrder(gitLabGateway);
            order.verify(gitLabGateway).findMergeRequest(projectId, "agent/STEADTRACK-501", "main");
            order.verify(gitLabGateway).closeMergeRequest(eq(projectId), eq(188L), contains("JI-61"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void onMemberConflictOrUpdated_defersToAfterCommitWhenOuterTransactionActive() {
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionStatus txStatus = new SimpleTransactionStatus();
        when(txManager.getTransaction(any())).thenReturn(txStatus);

        ObjectProvider<ReleaseGitLabGateway> gatewayProvider = mock(ObjectProvider.class);
        when(gatewayProvider.getIfAvailable()).thenReturn(gitLabGateway);
        AiReleaseLifecycleAdapter txAdapter = new AiReleaseLifecycleAdapter(
                repository, auditService, workItemMapper, workflowStateMapper, projectMapper,
                gatewayProvider, jointIterationRepository, txManager);

        long projectId = 17L;
        Project project = new Project();
        project.setId(projectId);
        project.setKey("STEADTRACK");
        project.setOwnerId(6L);
        when(projectMapper.findByIdActive(projectId)).thenReturn(project);
        when(workItemMapper.findByIdIncludingDeleted(5002L))
                .thenReturn(item(5002L, projectId, "STEADTRACK-502", 602L, 1L));

        MemberStateEvent event = new MemberStateEvent(
                62L, "JI-62", projectId, 1, 5002L, "STEADTRACK-502",
                MemberStatus.SOURCE_UPDATED, List.of(), "a".repeat(40), "源分支更新");

        TransactionSynchronizationManager.initSynchronization();
        try {
            txAdapter.onMemberConflictOrUpdated(event);

            // 外层活跃事务未提交前不得另起新事务写 work_item_event/notification，避免行锁自死锁
            verify(txManager, never()).getTransaction(any());
            verify(auditService, never()).appendWorkItemEvent(
                    eq(5002L), anyString(), any(), anyString(), anyLong());

            List<TransactionSynchronization> syncs =
                    TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).isNotEmpty();
            syncs.forEach(TransactionSynchronization::afterCommit);

            verify(txManager).getTransaction(any());
            verify(txManager).commit(txStatus);
            verify(auditService).appendWorkItemEvent(
                    5002L, "ji_source_updated", null, "JI-62 r1 SOURCE_UPDATED", 6L);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static WorkflowState state(long id, long projectId, String category, String name) {
        WorkflowState s = new WorkflowState();
        s.setId(id);
        s.setProjectId(projectId);
        s.setCategory(category);
        s.setName(name);
        return s;
    }

    private static WorkItem item(long id, long projectId, String itemKey, long stateId, long version) {
        WorkItem item = new WorkItem();
        item.setId(id);
        item.setProjectId(projectId);
        item.setItemKey(itemKey);
        item.setStateId(stateId);
        item.setVersion(version);
        item.setTitle("测试工作项 " + itemKey);
        return item;
    }
}
