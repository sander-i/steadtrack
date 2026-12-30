package com.steadtrack.integration.core.binding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectIdentityPort;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.CicdTriggerPolicyRecord;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link CicdTriggerPolicyService} 角色 + 用户白名单 + 环境维度鉴权单测。
 */
class CicdTriggerPolicyServiceTest {

    private IntegrationCoreRepository repository;
    private ProjectIdentityPort projectIdentityPort;
    private CicdTriggerPolicyService service;

    @BeforeEach
    void setUp() {
        repository = mock(IntegrationCoreRepository.class);
        projectIdentityPort = mock(ProjectIdentityPort.class);
        when(repository.isActiveCicdBinding(10L, 20L)).thenReturn(true);
        service = new CicdTriggerPolicyService(repository, projectIdentityPort);
    }

    @Test
    void systemAdminAlwaysAllowed() {
        SteadTrackPrincipal admin = principal(1L, true);
        assertThat(service.canTrigger(10L, 20L, "prod", "deploy/api", admin)).isTrue();
    }

    @Test
    void deniesForeignOrInactiveBindingsAndDisabledEnvironmentPolicies() {
        assertThat(service.canTrigger(11L, 20L, "prod", "job", principal(1L, true))).isFalse();
        when(projectIdentityPort.roleOfProjectId(10L, 3L)).thenReturn(ProjectRole.OWNER);
        when(repository.findCicdPolicy(20L, "prod")).thenReturn(Optional.of(new CicdTriggerPolicyRecord(
                1L, 10L, 20L, "prod", Set.of("OWNER"), Set.of(), List.of(), false,
                1L, 1L, Instant.EPOCH, Instant.EPOCH)));
        assertThat(service.canTrigger(10L, 20L, "PROD", "job", principal(3L, false))).isFalse();
    }

    @Test
    void nonMemberAlwaysDenied() {
        SteadTrackPrincipal outsider = principal(2L, false);
        when(projectIdentityPort.roleOfProjectId(10L, 2L)).thenReturn(null);
        assertThat(service.canTrigger(10L, 20L, "default", "job-a", outsider)).isFalse();
    }

    @Test
    void defaultsToAdminAndOwnerWhenNoPolicyExists() {
        when(repository.findCicdPolicy(20L, "default")).thenReturn(Optional.empty());
        when(projectIdentityPort.roleOfProjectId(10L, 3L)).thenReturn(ProjectRole.OWNER);
        when(projectIdentityPort.roleOfProjectId(10L, 4L)).thenReturn(ProjectRole.MEMBER);
        when(projectIdentityPort.roleOfProjectId(10L, 5L)).thenReturn(ProjectRole.VIEWER);

        assertThat(service.canTrigger(10L, 20L, "default", "job-a", principal(3L, false))).isTrue();
        assertThat(service.canTrigger(10L, 20L, "default", "job-a", principal(4L, false))).isFalse();
        assertThat(service.canTrigger(10L, 20L, "default", "job-a", principal(5L, false))).isFalse();
    }

    @Test
    void userWhitelistAllowsSpecificMemberForEnvironmentAndJobPattern() {
        CicdTriggerPolicyRecord testPolicy = new CicdTriggerPolicyRecord(
                100L, 10L, 20L, "test",
                Set.of("ADMIN", "OWNER"),
                Set.of(42L),
                List.of("backend/**", "frontend/preview-*"),
                true, 1L, 1L, Instant.EPOCH, Instant.EPOCH);
        when(repository.findCicdPolicy(20L, "test")).thenReturn(Optional.of(testPolicy));
        when(projectIdentityPort.roleOfProjectId(10L, 42L)).thenReturn(ProjectRole.MEMBER);
        when(projectIdentityPort.roleOfProjectId(10L, 43L)).thenReturn(ProjectRole.MEMBER);

        // 命中用户白名单且 Job 匹配
        assertThat(service.canTrigger(10L, 20L, "test", "backend/steadtrack/build", principal(42L, false))).isTrue();
        assertThat(service.canTrigger(10L, 20L, "test", "frontend/preview-web", principal(42L, false))).isTrue();
        // 命中用户白名单但 Job 不匹配
        assertThat(service.canTrigger(10L, 20L, "test", "prod/release", principal(42L, false))).isFalse();
        // 未命中用户白名单且角色不在 allowed_roles
        assertThatThrownBy(() -> service.requireCanTrigger(10L, 20L, "test", "backend/steadtrack/build", principal(43L, false)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.CICD_TRIGGER_DENIED);
    }

    @Test
    void unknownEnvFallsBackToDefaultPolicy() {
        CicdTriggerPolicyRecord defaultPolicy = new CicdTriggerPolicyRecord(
                101L, 10L, 20L, "default",
                Set.of("ADMIN", "OWNER", "MEMBER"),
                Set.of(),
                List.of(),
                true, 0L, 1L, Instant.EPOCH, Instant.EPOCH);
        when(repository.findCicdPolicy(20L, "staging")).thenReturn(Optional.empty());
        when(repository.findCicdPolicy(20L, "default")).thenReturn(Optional.of(defaultPolicy));
        when(projectIdentityPort.roleOfProjectId(10L, 9L)).thenReturn(ProjectRole.MEMBER);

        assertThat(service.canTrigger(10L, 20L, "staging", "any-job", principal(9L, false))).isTrue();
    }

    private static SteadTrackPrincipal principal(long userId, boolean admin) {
        return new SteadTrackPrincipal(userId, "u" + userId, admin);
    }
}
