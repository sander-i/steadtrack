// SPDX-License-Identifier: MIT
package com.steadtrack.project.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.ProjectRolePort;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.Etag;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.domain.IterationStatus;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.ProjectIterationStageSetting;
import com.steadtrack.project.dto.IterationStageSettingResponse;
import com.steadtrack.project.dto.IterationStageSettingResponse.Stage;
import com.steadtrack.project.dto.UpdateIterationStageSettingsRequest;
import com.steadtrack.project.dto.UpdateIterationStageSettingsRequest.StageToggle;
import com.steadtrack.project.repository.ProjectIterationStageSettingMapper;
import com.steadtrack.project.repository.ProjectMapper;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目级迭代阶段开关（V33）。
 *
 * <p>未配置时默认七阶段全启用；读写遵循项目设置约定：读用 VIEW，写用 MANAGE_PROJECT，
 * 更新强制 If-Match 乐观锁且至少保留一个启用阶段。</p>
 */
@Service
public class IterationStageSettingService {

    private final ProjectMapper projectMapper;
    private final ProjectIterationStageSettingMapper settingMapper;
    private final ProjectRolePort projectRolePort;

    public IterationStageSettingService(ProjectMapper projectMapper,
            ProjectIterationStageSettingMapper settingMapper,
            ProjectRolePort projectRolePort) {
        this.projectMapper = projectMapper;
        this.settingMapper = settingMapper;
        this.projectRolePort = projectRolePort;
    }

    /**
     * 读取项目阶段开关；未配置时返回七阶段全启用。
     */
    @Transactional
    public IterationStageSettingResponse get(String projectKey) {
        Project project = requireProject(projectKey);
        settingMapper.ensureDefaults(project.getId());
        return toResponse(project.getId());
    }

    /**
     * 更新项目阶段开关（If-Match 乐观锁 + MANAGE_PROJECT）。
     */
    @Transactional
    public IterationStageSettingResponse update(String projectKey, String ifMatchHeader,
            UpdateIterationStageSettingsRequest request, SteadTrackPrincipal principal) {
        Project project = requireProject(projectKey);
        requireActive(project);
        requirePermission(project, principal, ProjectPermission.MANAGE_PROJECT);
        if (request == null) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "请求体不能为空");
        }
        long expectedVersion = Etag.parse(ifMatchHeader);
        settingMapper.ensureDefaults(project.getId());
        List<ProjectIterationStageSetting> locked = settingMapper.lockByProjectId(project.getId());
        long currentVersion = maxVersion(locked);
        if (currentVersion != expectedVersion) {
            throw new ConflictException(ErrorCode.CONCURRENT_MODIFICATION,
                    "迭代阶段设置已被他人修改，期望版本 " + expectedVersion
                            + "，当前版本 " + currentVersion);
        }

        Map<IterationStatus, Boolean> desired = new EnumMap<>(IterationStatus.class);
        for (ProjectIterationStageSetting row : locked) {
            desired.put(IterationStatus.from(row.getStageCode()), Boolean.TRUE.equals(row.getEnabled()));
        }
        // 缺失行按默认启用补齐
        for (IterationStatus status : IterationStatus.values()) {
            desired.putIfAbsent(status, Boolean.TRUE);
        }

        if (request.stages() != null) {
            for (StageToggle toggle : request.stages()) {
                if (toggle == null || toggle.stageCode() == null || toggle.enabled() == null) {
                    throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                            "stages 每项必须包含 stageCode 与 enabled");
                }
                IterationStatus status = IterationStatus.from(toggle.stageCode());
                if (status == null) {
                    throw new BadRequestException(ErrorCode.VALIDATION_FAILED,
                            "未知迭代阶段：" + toggle.stageCode());
                }
                desired.put(status, toggle.enabled());
            }
        }
        long enabledCount = desired.values().stream().filter(Boolean::booleanValue).count();
        if (enabledCount < 1) {
            throw new BadRequestException(ErrorCode.VALIDATION_FAILED, "至少保留一个启用的迭代阶段");
        }

        long nextVersion = currentVersion + 1;
        Long actorId = principal == null ? null : principal.userId();
        for (IterationStatus status : IterationStatus.values()) {
            settingMapper.updateStage(project.getId(), status.name(),
                    Boolean.TRUE.equals(desired.get(status)), actorId, nextVersion);
        }
        return toResponse(project.getId());
    }

    /**
     * 某阶段当前是否启用（缺省视为启用）。
     */
    public boolean isStageEnabled(long projectId, IterationStatus status) {
        if (status == null) {
            return false;
        }
        for (ProjectIterationStageSetting row : settingMapper.findByProjectId(projectId)) {
            if (status.name().equals(row.getStageCode())) {
                return Boolean.TRUE.equals(row.getEnabled());
            }
        }
        return true;
    }

    /**
     * 项目当前已启用的阶段（固定顺序）。
     */
    public List<IterationStatus> enabledStages(long projectId) {
        Map<IterationStatus, Boolean> enabled = new EnumMap<>(IterationStatus.class);
        for (ProjectIterationStageSetting row : settingMapper.findByProjectId(projectId)) {
            IterationStatus status = IterationStatus.from(row.getStageCode());
            if (status != null) {
                enabled.put(status, Boolean.TRUE.equals(row.getEnabled()));
            }
        }
        List<IterationStatus> result = new ArrayList<>();
        for (IterationStatus status : IterationStatus.values()) {
            if (enabled.getOrDefault(status, Boolean.TRUE)) {
                result.add(status);
            }
        }
        return result;
    }

    private IterationStageSettingResponse toResponse(long projectId) {
        Map<IterationStatus, ProjectIterationStageSetting> rows = new HashMap<>();
        long version = 0L;
        for (ProjectIterationStageSetting row : settingMapper.findByProjectId(projectId)) {
            IterationStatus status = IterationStatus.from(row.getStageCode());
            if (status != null) {
                rows.put(status, row);
            }
            if (row.getVersion() != null && row.getVersion() > version) {
                version = row.getVersion();
            }
        }
        List<Stage> stages = new ArrayList<>();
        for (IterationStatus status : IterationStatus.values()) {
            ProjectIterationStageSetting row = rows.get(status);
            stages.add(new Stage(status.name(), status.label(), status.stageOrder(),
                    row == null || Boolean.TRUE.equals(row.getEnabled())));
        }
        return new IterationStageSettingResponse(version, stages);
    }

    private static long maxVersion(List<ProjectIterationStageSetting> rows) {
        long max = 0L;
        for (ProjectIterationStageSetting row : rows) {
            if (row.getVersion() != null && row.getVersion() > max) {
                max = row.getVersion();
            }
        }
        return max;
    }

    private Project requireProject(String projectKey) {
        Project project = projectKey == null ? null : projectMapper.findByKey(projectKey.trim());
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return project;
    }

    private void requireActive(Project project) {
        if (project.isArchived()) {
            throw new ConflictException(ErrorCode.PROJECT_ARCHIVED,
                    ErrorCode.PROJECT_ARCHIVED.message());
        }
    }

    private void requirePermission(Project project, SteadTrackPrincipal principal,
            ProjectPermission permission) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录用户无权修改迭代阶段设置");
        }
        if (principal.systemAdmin()) {
            return;
        }
        ProjectRole role = projectRolePort.roleOf(project.getKey(), principal.userId());
        if (role == null || !role.allows(permission)) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN,
                    "缺少项目设置权限：" + permission.name());
        }
    }
}
