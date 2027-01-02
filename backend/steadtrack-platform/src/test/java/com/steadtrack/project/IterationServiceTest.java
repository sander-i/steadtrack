package com.steadtrack.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.project.api.IterationBranchPort;
import com.steadtrack.project.api.WorkItemLinkPort;
import com.steadtrack.project.api.WorkItemLinkPort.ItemSummary;
import com.steadtrack.project.api.WorkItemStatsPort;
import com.steadtrack.project.api.WorkItemStatsPort.ProjectItemCounts;
import com.steadtrack.project.domain.Iteration;
import com.steadtrack.project.domain.IterationStatus;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.dto.IterationCreateRequest;
import com.steadtrack.project.dto.IterationResponse;
import com.steadtrack.project.dto.IterationUpdateRequest;
import com.steadtrack.project.repository.IterationMapper;
import com.steadtrack.project.repository.IterationWorkItemMapper;
import com.steadtrack.project.repository.ProjectMapper;
import com.steadtrack.project.service.IterationService;
import com.steadtrack.project.service.IterationStageSettingService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link IterationService} 单元测试：分支校验、工作项挂载、阶段启用校验与删除保护。
 */
class IterationServiceTest {

    private ProjectMapper projectMapper;
    private IterationMapper iterationMapper;
    private IterationWorkItemMapper linkMapper;
    private WorkItemLinkPort workItemLinkPort;
    private WorkItemStatsPort statsPort;
    private IterationBranchPort branchPort;
    private IterationStageSettingService stageSettingService;
    private PermissionService permissionService;
    private IterationService service;

    private final Map<Long, Iteration> store = new LinkedHashMap<>();
    private final Map<Long, Set<Long>> links = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong(1);
    private final List<Long> linkInserts = new ArrayList<>();

    @BeforeEach
    void setUp() {
        projectMapper = mock(ProjectMapper.class);
        iterationMapper = mock(IterationMapper.class);
        linkMapper = mock(IterationWorkItemMapper.class);
        workItemLinkPort = mock(WorkItemLinkPort.class);
        statsPort = mock(WorkItemStatsPort.class);
        branchPort = mock(IterationBranchPort.class);
        stageSettingService = mock(IterationStageSettingService.class);
        permissionService = mock(PermissionService.class);

        Project project = new Project();
        project.setId(42L);
        project.setKey("PROJ");
        project.setStatus("ACTIVE");
        lenient().when(projectMapper.findByKey("PROJ")).thenReturn(project);

        lenient().when(stageSettingService.isStageEnabled(anyLong(), any()))
                .thenReturn(true);
        lenient().when(stageSettingService.enabledStages(anyLong()))
                .thenReturn(List.of(IterationStatus.values()));
        lenient().when(iterationMapper.countByName(anyLong(), any(), anyLong())).thenReturn(0L);
        lenient().when(iterationMapper.insert(any(Iteration.class))).thenAnswer(inv -> {
            Iteration it = inv.getArgument(0);
            it.setId(seq.getAndIncrement());
            store.put(it.getId(), it);
            return 1;
        });
        lenient().when(iterationMapper.findById(anyLong(), anyLong()))
                .thenAnswer(inv -> store.get(inv.<Long>getArgument(0)));
        lenient().when(iterationMapper.updateIteration(anyLong(), anyLong(), any(), any(), any(),
                any(), any(), any(), any(), anyInt())).thenAnswer(inv -> {
                    Iteration it = store.get(inv.getArgument(0));
                    if (it == null) {
                        return 0;
                    }
                    it.setName(inv.getArgument(2));
                    it.setGoal(inv.getArgument(3));
                    it.setStatus(inv.getArgument(4));
                    it.setBaseBranch(inv.getArgument(5));
                    it.setBaseSha(inv.getArgument(6));
                    it.setStartDate(inv.getArgument(7));
                    it.setEndDate(inv.getArgument(8));
                    it.setSort(inv.getArgument(9));
                    return 1;
                });
        lenient().when(linkMapper.insertIgnore(anyLong(), anyLong(), anyLong(),
                any())).thenAnswer(inv -> {
                    links.computeIfAbsent(inv.<Long>getArgument(1), k -> new LinkedHashSet<>())
                            .add(inv.getArgument(2));
                    linkInserts.add(inv.getArgument(2));
                    return 1;
                });
        lenient().when(linkMapper.findWorkItemIdsByIterationId(anyLong()))
                .thenAnswer(inv -> new ArrayList<>(
                        links.getOrDefault(inv.<Long>getArgument(0), Set.of())));
        lenient().when(linkMapper.deleteByIterationId(anyLong()))
                .thenAnswer(inv -> {
                    links.remove(inv.<Long>getArgument(0));
                    return 1;
                });
        lenient().when(workItemLinkPort.findActiveItems(anyLong(), anyCollection()))
                .thenAnswer(inv -> inv.<java.util.Collection<Long>>getArgument(1).stream()
                        .map(id -> new ItemSummary(id, "PROJ-" + id, "item-" + id, "TASK"))
                        .toList());
        lenient().when(workItemLinkPort.findMountedItems(anyLong(), anyLong()))
                .thenAnswer(inv -> links.getOrDefault(inv.<Long>getArgument(1), Set.of()).stream()
                        .map(id -> new ItemSummary(id, "PROJ-" + id, "item-" + id, "TASK"))
                        .toList());
        lenient().when(statsPort.countsByIterationIds(anyCollection())).thenReturn(Map.of());
        lenient().when(branchPort.repositoryConfigured(42L)).thenReturn(false);

        service = new IterationService(projectMapper, iterationMapper, linkMapper,
                statsPort, workItemLinkPort, branchPort, stageSettingService, permissionService);
    }

    private static IterationCreateRequest create(String status, String baseBranch, List<Long> items) {
        return new IterationCreateRequest("Sprint 1", null, status, baseBranch, items,
                null, null, null);
    }

    private Iteration seed(String status) {
        Iteration it = new Iteration();
        it.setId(seq.getAndIncrement());
        it.setProjectId(42L);
        it.setName("Sprint existing");
        it.setStatus(status);
        it.setSort(0);
        store.put(it.getId(), it);
        return it;
    }

    @Test
    void repositoryBoundProjectRequiresExistingBaseBranchAndSnapshotsSha() {
        when(branchPort.repositoryConfigured(42L)).thenReturn(true);
        when(branchPort.resolveBranchHeadSha(42L, "main"))
                .thenReturn("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        when(branchPort.resolveBranchHeadSha(42L, "missing")).thenReturn(null);

        // 缺 baseBranch → 400
        assertThatThrownBy(() -> service.create("PROJ", create(null, null, null)))
                .isInstanceOf(BadRequestException.class);
        // 不存在分支 → 400
        assertThatThrownBy(() -> service.create("PROJ", create(null, "missing", null)))
                .isInstanceOf(BadRequestException.class);
        assertThat(store).isEmpty();

        IterationResponse created = service.create("PROJ", create(null, "main", null));
        assertThat(created.baseBranch()).isEqualTo("main");
        assertThat(created.baseSha()).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        assertThat(created.status()).isEqualTo("DEV");
    }

    @Test
    void projectWithoutRepositoryAllowsEmptyBaseBranch() {
        IterationResponse created = service.create("PROJ", create(null, null, null));
        assertThat(created.baseBranch()).isNull();
        assertThat(created.baseSha()).isNull();
    }

    @Test
    void createMountsItemsDeduplicatedAndRejectsInvalidOrCrossProjectItems() {
        when(workItemLinkPort.findActiveItems(42L, Set.of(10L, 20L)))
                .thenReturn(List.of(new ItemSummary(10L, "PROJ-1", "a", "TASK"),
                        new ItemSummary(20L, "PROJ-2", "b", "TASK")));
        when(workItemLinkPort.findActiveItems(42L, Set.of(99L))).thenReturn(List.of());

        IterationResponse created = service.create("PROJ",
                create(null, null, List.of(10L, 20L, 10L, 20L)));
        assertThat(created.items()).hasSize(2);
        assertThat(linkInserts).containsExactly(10L, 20L);
        assertThat(links.get(created.id())).containsExactly(10L, 20L);

        assertThatThrownBy(() -> service.create("PROJ", create(null, null, List.of(99L))))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("不存在、已删除或不属于当前项目");
    }

    @Test
    void disabledStageRejectedForCreateAndEnterButLeavingDisabledStageAllowed() {
        when(stageSettingService.isStageEnabled(42L, IterationStatus.GRAY)).thenReturn(false);
        assertThatThrownBy(() -> service.create("PROJ", create("GRAY", null, null)))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("未启用");

        Iteration existing = seed("GRAY");
        // 停留在禁用阶段（状态未变化）允许
        IterationResponse stayed = service.update("PROJ", existing.getId(),
                new IterationUpdateRequest(null, null, "GRAY", null, null, null, null, null));
        assertThat(stayed.status()).isEqualTo("GRAY");
        // 从禁用阶段迁出到启用阶段允许
        IterationResponse left = service.update("PROJ", existing.getId(),
                new IterationUpdateRequest(null, null, "DEV", null, null, null, null, null));
        assertThat(left.status()).isEqualTo("DEV");
        // 再尝试进入禁用阶段拒绝
        assertThatThrownBy(() -> service.update("PROJ", existing.getId(),
                new IterationUpdateRequest(null, null, "GRAY", null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void updateReplacesLinksOnlyWhenSetDiffersAndValidatesBranch() {
        IterationResponse created = service.create("PROJ", create(null, null, List.of(10L)));
        long id = created.id();

        // 相同集合不重写
        service.update("PROJ", id,
                new IterationUpdateRequest(null, null, null, null, List.of(10L), null, null, null));
        assertThat(linkInserts).hasSize(1);

        // 新集合替换
        service.update("PROJ", id,
                new IterationUpdateRequest(null, null, null, null, List.of(10L, 20L), null, null, null));
        assertThat(links.get(id)).containsExactly(10L, 20L);
        assertThat(linkInserts).containsExactly(10L, 10L, 20L);

        // 仓库绑定项目更新分支必须存在
        when(branchPort.repositoryConfigured(42L)).thenReturn(true);
        when(branchPort.resolveBranchHeadSha(42L, "release/v2"))
                .thenReturn("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
        assertThatThrownBy(() -> service.update("PROJ", id,
                new IterationUpdateRequest(null, null, null, "nope", null, null, null, null)))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("基线分支不存在");
        IterationResponse moved = service.update("PROJ", id,
                new IterationUpdateRequest(null, null, null, "release/v2", null, null, null, null));
        assertThat(moved.baseBranch()).isEqualTo("release/v2");
        assertThat(moved.baseSha()).isEqualTo("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
    }

    @Test
    void deleteReferencedIterationReturns3016() {
        Iteration existing = seed("DEV");
        when(statsPort.countsByIterationIds(List.of(existing.getId())))
                .thenReturn(Map.of(existing.getId(), new ProjectItemCounts(1, 0)));
        assertThatThrownBy(() -> service.delete("PROJ", existing.getId()))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("仍被");
        verify(iterationMapper, never()).deleteIteration(anyLong(), anyLong());

        when(statsPort.countsByIterationIds(List.of(existing.getId()))).thenReturn(Map.of());
        service.delete("PROJ", existing.getId());
        verify(iterationMapper).deleteIteration(eq(existing.getId()), eq(42L));
    }
}
