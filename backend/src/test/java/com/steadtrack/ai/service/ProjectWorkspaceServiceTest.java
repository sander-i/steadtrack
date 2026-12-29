package com.steadtrack.ai.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.steadtrack.ai.domain.AiModels.ProjectWorkspace;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceResponse;
import com.steadtrack.ai.dto.AiDtos.ProjectWorkspaceUpdateRequest;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.ProjectWorkspaceRow;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.PermissionService;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.project.domain.Project;
import com.steadtrack.workitem.service.WorkItemQueryService;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** STEADTRACK-38 单测：项目工作区 GET/PUT 权限、校验、乐观锁、审计与响应转换。 */
class ProjectWorkspaceServiceTest {

    private static final SteadTrackPrincipal ADMIN = new SteadTrackPrincipal(1L, "admin", true);
    private static final SteadTrackPrincipal MANAGE_USER = new SteadTrackPrincipal(2L, "owner", false);
    private static final SteadTrackPrincipal MEMBER = new SteadTrackPrincipal(3L, "member", false);

    private final AiRepository repository = mock(AiRepository.class);
    private final WorkItemQueryService workItemQueryService = mock(WorkItemQueryService.class);
    private final PermissionService permissionService = mock(PermissionService.class);
    private final AiAuditService auditService = mock(AiAuditService.class);
    private ProjectWorkspaceService service;
    private Project project;

    @BeforeEach
    void setUp() {
        service = new ProjectWorkspaceService(repository, workItemQueryService, permissionService,
                auditService);
        project = new Project();
        project.setId(10L);
        project.setKey("PRJ");
        project.setName("演示项目");
        when(workItemQueryService.requireProject("PRJ")).thenReturn(project);
    }

    @Test
    void getWorkspaceReturnsDefaultsWhenMissingAndChecksViewPermission() {
        when(repository.findProjectWorkspace(10L)).thenReturn(Optional.empty());

        ProjectWorkspaceResponse response = service.getWorkspace("PRJ");

        assertThat(response.projectId()).isEqualTo(10L);
        assertThat(response.projectKey()).isEqualTo("PRJ");
        assertThat(response.projectName()).isEqualTo("演示项目");
        assertThat(response.name()).isEqualTo("演示项目");
        assertThat(response.workspacePath()).isEmpty();
        assertThat(response.repositoryUrl()).isEmpty();
        assertThat(response.gitlabProjectId()).isEmpty();
        assertThat(response.defaultBranch()).isEmpty();
        assertThat(response.previewUrlTemplate()).isEmpty();
        assertThat(response.hasRepositoryLink()).isFalse();
        assertThat(response.hasPreviewTemplate()).isFalse();
        assertThat(response.repositoryMappingComplete()).isFalse();
        assertThat(response.version()).isZero();
        assertThat(response.updatedBy()).isNull();
        assertThat(response.updatedByName()).isNull();
        assertThat(response.updatedAt()).isNull();
        verify(workItemQueryService).requireMember(project);
        verify(workItemQueryService).requirePermission(project, ProjectPermission.VIEW);
    }

    @Test
    void getWorkspaceMapsStoredFieldsAndUpdatedByName() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-20T10:15:30+08:00");
        when(repository.findProjectWorkspace(10L)).thenReturn(Optional.of(new ProjectWorkspace(
                5L, 10L, "主工作区", "/srv/ws", "https://gitlab.example.com/g/r.git", "42",
                "develop", "https://preview.example.com/{itemKey}", 2L, 7L, now)));
        when(auditService.displayName(7L)).thenReturn("张三");

        ProjectWorkspaceResponse response = service.getWorkspace("PRJ");

        assertThat(response.projectId()).isEqualTo(10L);
        assertThat(response.name()).isEqualTo("主工作区");
        assertThat(response.workspacePath()).isEqualTo("/srv/ws");
        assertThat(response.repositoryUrl()).isEqualTo("https://gitlab.example.com/g/r.git");
        assertThat(response.gitlabProjectId()).isEqualTo("42");
        assertThat(response.defaultBranch()).isEqualTo("develop");
        assertThat(response.previewUrlTemplate()).isEqualTo("https://preview.example.com/{itemKey}");
        assertThat(response.hasRepositoryLink()).isTrue();
        assertThat(response.hasPreviewTemplate()).isTrue();
        assertThat(response.repositoryMappingComplete()).isTrue();
        assertThat(response.version()).isEqualTo(2L);
        assertThat(response.updatedBy()).isEqualTo(7L);
        assertThat(response.updatedByName()).isEqualTo("张三");
        assertThat(response.updatedAt()).isEqualTo(now);
        verify(auditService).displayName(7L);
    }

    @Test
    void updateWorkspaceAllowsSystemAdminWithoutProjectPermissionAndTrimsFields() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-20T11:00:00+08:00");
        ProjectWorkspace before = new ProjectWorkspace(5L, 10L, "旧名", "", "", "", "", "", 1L,
                7L, now.minusDays(1));
        ProjectWorkspace saved = new ProjectWorkspace(5L, 10L, "新名称", "/ws", "https://gitlab.example.com/g/r",
                "42", "develop", "https://preview.example.com/{itemKey}", 2L, 1L, now);
        when(repository.findProjectWorkspace(10L))
                .thenReturn(Optional.of(before), Optional.of(saved));
        when(repository.upsertProjectWorkspace(any(ProjectWorkspace.class), eq(1L)))
                .thenReturn(true);
        when(auditService.displayName(1L)).thenReturn("管理员");

        ProjectWorkspaceResponse response = service.updateWorkspace("PRJ", 1L,
                new ProjectWorkspaceUpdateRequest("  新名称  ", " /ws ", " https://gitlab.example.com/g/r ",
                        " 42 ", " develop ", " https://preview.example.com/{itemKey} "),
                ADMIN);

        verifyNoInteractions(permissionService);
        ArgumentCaptor<ProjectWorkspace> captor =
                ArgumentCaptor.forClass(ProjectWorkspace.class);
        verify(repository).upsertProjectWorkspace(captor.capture(), eq(1L));
        ProjectWorkspace desired = captor.getValue();
        assertThat(desired.projectId()).isEqualTo(10L);
        assertThat(desired.name()).isEqualTo("新名称");
        assertThat(desired.workspacePath()).isEqualTo("/ws");
        assertThat(desired.repositoryUrl()).isEqualTo("https://gitlab.example.com/g/r");
        assertThat(desired.gitlabProjectId()).isEqualTo("42");
        assertThat(desired.defaultBranch()).isEqualTo("develop");
        assertThat(desired.previewUrlTemplate()).isEqualTo("https://preview.example.com/{itemKey}");
        assertThat(desired.version()).isZero();
        assertThat(desired.updatedBy()).isEqualTo(1L);

        assertThat(response.version()).isEqualTo(2L);
        assertThat(response.updatedByName()).isEqualTo("管理员");
        assertThat(response.repositoryMappingComplete()).isTrue();

        ArgumentCaptor<Map<String, Object>> dataCaptor = mapCaptor();
        verify(auditService).appendConfigEvent(eq(10L), eq("PROJECT_WORKSPACE_UPDATED"),
                eq("更新项目工作区「新名称」（版本 2）"), dataCaptor.capture());
        Map<String, Object> data = dataCaptor.getValue();
        assertThat(data).containsEntry("actorId", 1L)
                .containsEntry("projectId", 10L)
                .containsEntry("projectKey", "PRJ")
                .containsEntry("beforeVersion", 1L)
                .containsEntry("version", 2L);
        @SuppressWarnings("unchecked")
        Map<String, Object> snapshot = (Map<String, Object>) data.get("workspace");
        assertThat(snapshot).containsEntry("name", "新名称")
                .containsEntry("workspacePath", "/ws")
                .containsEntry("repositoryUrl", "https://gitlab.example.com/g/r")
                .containsEntry("gitlabProjectId", "42")
                .containsEntry("defaultBranch", "develop")
                .containsEntry("previewUrlTemplate", "https://preview.example.com/{itemKey}")
                .containsEntry("version", 2L);
        assertThat(data).containsKey("before");
    }

    @Test
    void updateWorkspaceRequiresManagePermissionForNonAdminAndDoesNotTouchStorage() {
        when(permissionService.has("PRJ", ProjectPermission.MANAGE_PROJECT)).thenReturn(false);

        assertThatThrownBy(() -> service.updateWorkspace("PRJ", 0L,
                new ProjectWorkspaceUpdateRequest("w", "", "", "", "", ""), MEMBER))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AI_PERMISSION_DENIED));
        verify(repository, never()).upsertProjectWorkspace(any(), anyLong());
        verify(auditService, never()).appendConfigEvent(anyLong(), anyString(), anyString(),
                any());

        when(permissionService.has("PRJ", ProjectPermission.MANAGE_PROJECT)).thenReturn(true);
        ProjectWorkspace saved = new ProjectWorkspace(5L, 10L, "w", "", "", "", "", "", 1L,
                2L, OffsetDateTime.now());
        when(repository.findProjectWorkspace(10L))
                .thenReturn(Optional.empty(), Optional.of(saved));
        when(repository.upsertProjectWorkspace(any(), eq(0L))).thenReturn(true);
        when(auditService.displayName(2L)).thenReturn("负责人");

        ProjectWorkspaceResponse response = service.updateWorkspace("PRJ", 0L,
                new ProjectWorkspaceUpdateRequest("w", "", "", "", "", ""), MANAGE_USER);

        assertThat(response.version()).isEqualTo(1L);
        assertThat(response.updatedByName()).isEqualTo("负责人");
        verify(permissionService, org.mockito.Mockito.times(2))
                .has("PRJ", ProjectPermission.MANAGE_PROJECT);
    }

    @Test
    void updateWorkspaceRejectsArchivedProjectBadVersionAndBlankNameFallsBack() {
        ProjectWorkspace saved = new ProjectWorkspace(5L, 10L, "演示项目", "", "", "", "", "", 1L,
                1L, OffsetDateTime.now());
        when(repository.findProjectWorkspace(10L))
                .thenReturn(Optional.empty(), Optional.of(saved));
        when(repository.upsertProjectWorkspace(any(), eq(0L))).thenReturn(true);
        when(auditService.displayName(1L)).thenReturn("管理员");

        ProjectWorkspaceResponse response = service.updateWorkspace("PRJ", 0L,
                new ProjectWorkspaceUpdateRequest("   ", null, null, null, null, null), ADMIN);
        assertThat(response.name()).isEqualTo("演示项目");

        ProjectWorkspaceResponse nullRequest = service.updateWorkspace("PRJ", 0L, null, ADMIN);
        assertThat(nullRequest.name()).isEqualTo("演示项目");

        assertThatThrownBy(() -> service.updateWorkspace("PRJ", -1L,
                new ProjectWorkspaceUpdateRequest("w", "", "", "", "", ""), ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("版本号");

        doThrow(new BadRequestException("项目已归档")).when(workItemQueryService)
                .requireActive(project);
        assertThatThrownBy(() -> service.updateWorkspace("PRJ", 0L,
                new ProjectWorkspaceUpdateRequest("w", "", "", "", "", ""), ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessage("项目已归档");
    }

    @Test
    void updateWorkspaceValidatesFieldLengths() {
        assertBadUpdate(req("x".repeat(201), "", "", "", "", ""), "工作区名称不能超过 200 字符");
        assertBadUpdate(req("w", "x".repeat(501), "", "", "", ""), "工作区路径不能超过 500 字符");
        assertBadUpdate(req("w", "", "https://" + "x".repeat(500), "1", "", ""),
                "仓库地址不能超过 500 字符");
        assertBadUpdate(req("w", "", "", "1".repeat(501), "", ""),
                "GitLab 项目 ID不能超过 500 字符");
        assertBadUpdate(req("w", "", "", "", "b".repeat(201), ""),
                "默认分支不能超过 200 字符");
        assertBadUpdate(req("w", "", "", "", "", "p".repeat(501)),
                "预览地址模板不能超过 500 字符");
        verify(repository, never()).upsertProjectWorkspace(any(), anyLong());
    }

    @Test
    void updateWorkspaceValidatesRepositoryPairUrlPrefixAndNumericGitlabId() {
        assertBadUpdate(req("w", "", "https://gitlab.example.com/g/r", "", "", ""), "同时填写");
        assertBadUpdate(req("w", "", "", "42", "", ""), "同时填写");
        assertBadUpdate(req("w", "", "ftp://gitlab.example.com/g/r", "42", "", ""), "http://");
        assertBadUpdate(req("w", "", "ssh://gitlab.example.com/g/r", "42", "", ""), "http://");
        assertBadUpdate(req("w", "", "https://gitlab.example.com/g/r", "42a", "", ""), "纯数字");
        assertBadUpdate(req("w", "", "https://gitlab.example.com/g/r", "4 2", "", ""), "纯数字");
        verify(repository, never()).upsertProjectWorkspace(any(), anyLong());

        when(repository.findProjectWorkspace(10L))
                .thenReturn(Optional.empty(), Optional.of(new ProjectWorkspace(5L, 10L, "w",
                        "", "http://gitlab.example.com/g/r", "42", "", "", 1L, 1L, OffsetDateTime.now())));
        when(repository.upsertProjectWorkspace(any(), eq(0L))).thenReturn(true);
        service.updateWorkspace("PRJ", 0L,
                req("w", "", "http://gitlab.example.com/g/r", "42", "", ""), ADMIN);

        when(repository.findProjectWorkspace(10L))
                .thenReturn(Optional.empty(), Optional.of(new ProjectWorkspace(5L, 10L, "w",
                        "", "git@example.com:g/r.git", "042", "", "", 2L, 1L,
                        OffsetDateTime.now())));
        when(repository.upsertProjectWorkspace(any(), eq(0L))).thenReturn(true);
        ProjectWorkspaceResponse gitAt = service.updateWorkspace("PRJ", 0L,
                req("w", "", "git@example.com:g/r.git", "042", "", ""), ADMIN);
        assertThat(gitAt.repositoryUrl()).isEqualTo("git@example.com:g/r.git");
        assertThat(gitAt.gitlabProjectId()).isEqualTo("042");
    }

    @Test
    void updateWorkspaceVersionConflictReportsCurrentVersionAndSkipsAudit() {
        ProjectWorkspace actual = new ProjectWorkspace(5L, 10L, "w", "", "", "", "", "", 3L,
                7L, OffsetDateTime.now());
        when(repository.findProjectWorkspace(10L))
                .thenReturn(Optional.of(actual), Optional.of(actual));
        when(repository.upsertProjectWorkspace(any(), eq(1L))).thenReturn(false);

        assertThatThrownBy(() -> service.updateWorkspace("PRJ", 1L,
                req("w", "", "", "", "", ""), ADMIN))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException business = (BusinessException) ex;
                    assertThat(business.getErrorCode())
                            .isEqualTo(ErrorCode.AI_CONFIG_VERSION_CONFLICT);
                    assertThat(business.getMessage()).contains("配置版本冲突");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> payload = (Map<String, Object>) business.getPayload();
                    assertThat(payload).containsEntry("currentVersion", 3L)
                            .containsEntry("expectedVersion", 1L);
                });
        verify(auditService, never()).appendConfigEvent(anyLong(), anyString(), anyString(),
                any());
    }

    @Test
    void staticRowConversionHandlesMissingWorkspaceAndFlags() {
        ProjectWorkspaceResponse empty = ProjectWorkspaceService.toResponse(
                new ProjectWorkspaceRow(20L, "PRJ2", "项目二", null, "张三"));
        assertThat(empty.projectId()).isEqualTo(20L);
        assertThat(empty.projectKey()).isEqualTo("PRJ2");
        assertThat(empty.projectName()).isEqualTo("项目二");
        assertThat(empty.name()).isEqualTo("项目二");
        assertThat(empty.workspacePath()).isEmpty();
        assertThat(empty.version()).isZero();
        assertThat(empty.updatedByName()).isEqualTo("张三");
        assertThat(empty.hasRepositoryLink()).isFalse();
        assertThat(empty.repositoryMappingComplete()).isFalse();

        OffsetDateTime now = OffsetDateTime.now();
        ProjectWorkspaceResponse partial = ProjectWorkspaceService.toResponse(
                new ProjectWorkspaceRow(10L, "PRJ", "项目一", new ProjectWorkspace(1L, 10L,
                        "", "", "https://git.example.com/x.git", "7", "", "", 4L, 9L, now), "李四"));
        assertThat(partial.name()).isEqualTo("项目一");
        assertThat(partial.hasRepositoryLink()).isTrue();
        assertThat(partial.hasPreviewTemplate()).isFalse();
        assertThat(partial.repositoryMappingComplete()).isFalse();
        assertThat(partial.version()).isEqualTo(4L);
        assertThat(partial.updatedAt()).isEqualTo(now);

        ProjectWorkspaceResponse previewOnly = ProjectWorkspaceService.toResponse(
                new ProjectWorkspaceRow(10L, "PRJ", "项目一", new ProjectWorkspace(1L, 10L, "w",
                        "", "", "7", "main", "https://pv.example.com/{itemKey}", 5L, null, now), null));
        assertThat(previewOnly.hasRepositoryLink()).isFalse();
        assertThat(previewOnly.hasPreviewTemplate()).isTrue();
        assertThat(previewOnly.repositoryMappingComplete()).isFalse();
    }

    private void assertBadUpdate(ProjectWorkspaceUpdateRequest request, String messagePart) {
        assertThatThrownBy(() -> service.updateWorkspace("PRJ", 0L, request, ADMIN))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining(messagePart);
    }

    private static ProjectWorkspaceUpdateRequest req(String name, String workspacePath,
            String repositoryUrl, String gitlabProjectId, String defaultBranch,
            String previewUrlTemplate) {
        return new ProjectWorkspaceUpdateRequest(name, workspacePath, repositoryUrl,
                gitlabProjectId, defaultBranch, previewUrlTemplate);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
