package com.steadtrack.integration.core.binding;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.ProjectIdentityPort;
import com.steadtrack.common.security.ProjectIdentityPort.ProjectRef;
import com.steadtrack.common.security.ProjectRole;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.CicdTriggerPolicyRecord;
import com.steadtrack.integration.core.domain.IntegrationCoreModels.ProjectBindingRecord;
import com.steadtrack.integration.core.dto.IntegrationDtos.UpsertCicdPolicyRequest;
import com.steadtrack.integration.core.repository.IntegrationCoreRepository;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * CI/CD（Jenkins 等）触发权限策略服务（ADR-INT-06）。
 *
 * <p>判定规则：系统管理员直接放行；其余用户必须是项目活跃成员，且满足
 * {@code role ∈ allowed_roles OR userId ∈ allowed_user_ids}（若配置 {@code allowed_job_patterns}
 * 须同时匹配目标 Job 路径）。未配置策略时默认仅允许 {@code ADMIN / OWNER}。</p>
 */
@Service
public class CicdTriggerPolicyService {

    public static final String DEFAULT_ENV_KEY = "default";
    private static final Set<String> DEFAULT_ROLES = Set.of(ProjectRole.ADMIN.name(), ProjectRole.OWNER.name());
    private static final Set<String> VALID_ROLES = Set.of(
            ProjectRole.ADMIN.name(), ProjectRole.OWNER.name(),
            ProjectRole.MEMBER.name(), ProjectRole.VIEWER.name());

    private final IntegrationCoreRepository repository;
    private final ProjectIdentityPort projectIdentityPort;

    public CicdTriggerPolicyService(
            IntegrationCoreRepository repository,
            ProjectIdentityPort projectIdentityPort) {
        this.repository = repository;
        this.projectIdentityPort = projectIdentityPort;
    }

    /** 列出项目全部 CI/CD 触发策略。 */
    @Transactional(readOnly = true)
    public List<CicdTriggerPolicyRecord> listByProject(String projectKey, SteadTrackPrincipal principal) {
        ProjectRef project = requireProject(projectKey);
        requireMember(project, principal);
        return repository.listCicdPoliciesByProject(project.id());
    }

    /** 新增或覆盖保存某绑定 + 环境的触发策略。 */
    @Transactional(rollbackFor = Exception.class)
    public CicdTriggerPolicyRecord upsert(
            String projectKey, UpsertCicdPolicyRequest request, SteadTrackPrincipal principal) {
        ProjectRef project = requireProject(projectKey);
        requireCanManage(project, principal);
        ProjectBindingRecord binding = repository.findBindingById(request.bindingId(), project.id())
                .orElseThrow(() -> new NotFoundException("项目集成绑定不存在"));
        if (!"CICD".equalsIgnoreCase(binding.domain())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "仅 CICD 领域绑定支持配置触发策略");
        }
        String envKey = normalizeEnvKey(request.envKey());
        Set<String> normalizedRoles = normalizeRoles(request.allowedRoles());
        Set<Long> normalizedUsers = request.allowedUserIds() == null
                ? Set.of()
                : request.allowedUserIds().stream()
                        .filter(id -> id != null && id > 0)
                        .collect(LinkedHashSet::new, Set::add, Set::addAll);
        List<String> patterns = request.allowedJobPatterns() == null
                ? List.of()
                : request.allowedJobPatterns().stream()
                        .filter(p -> p != null && !p.isBlank())
                        .map(String::trim)
                        .toList();
        boolean enabled = request.enabled() == null || request.enabled();
        Long actorId = principal == null ? null : principal.userId();

        repository.upsertCicdPolicy(
                project.id(), binding.id(), envKey, normalizedRoles, normalizedUsers,
                patterns, enabled, actorId);
        return repository.findCicdPolicy(binding.id(), envKey)
                .orElseThrow(() -> new IllegalStateException("触发策略保存后未找到记录"));
    }

    /**
     * 评估指定用户是否允许在某绑定和环境下触发目标 Job。
     *
     * @param projectId 项目 ID
     * @param bindingId CICD 绑定 ID
     * @param envKey 环境标识（空值回退 {@code default}）
     * @param jobPath 目标 Job 路径（可选）
     * @param principal 当前调用者
     * @return 是否允许触发
     */
    @Transactional(readOnly = true)
    public boolean canTrigger(
            long projectId, long bindingId, String envKey, String jobPath, SteadTrackPrincipal principal) {
        if (principal == null) {
            return false;
        }
        if (!repository.isActiveCicdBinding(projectId, bindingId)) {
            return false;
        }
        if (principal.systemAdmin()) {
            return true;
        }
        ProjectRole role = projectIdentityPort.roleOfProjectId(projectId, principal.userId());
        if (role == null) {
            return false;
        }
        String resolvedEnv = normalizeEnvKey(envKey);
        Optional<CicdTriggerPolicyRecord> policyOpt = repository.findCicdPolicy(bindingId, resolvedEnv);
        if (policyOpt.isEmpty() && !DEFAULT_ENV_KEY.equals(resolvedEnv)) {
            policyOpt = repository.findCicdPolicy(bindingId, DEFAULT_ENV_KEY);
        }
        if (policyOpt.isEmpty()) {
            return DEFAULT_ROLES.contains(role.name());
        }
        CicdTriggerPolicyRecord policy = policyOpt.get();
        if (policy.projectId() != projectId || !policy.enabled()) {
            return false;
        }
        boolean principalMatched = policy.allowedRoles().contains(role.name())
                || policy.allowedUserIds().contains(principal.userId());
        if (!principalMatched) {
            return false;
        }
        return matchesAnyPattern(jobPath, policy.allowedJobPatterns());
    }

    /**
     * 强制校验触发权限，不通过时抛出 {@link ErrorCode#CICD_TRIGGER_DENIED}。
     */
    public void requireCanTrigger(
            long projectId, long bindingId, String envKey, String jobPath, SteadTrackPrincipal principal) {
        if (!canTrigger(projectId, bindingId, envKey, jobPath, principal)) {
            throw new BusinessException(ErrorCode.CICD_TRIGGER_DENIED,
                    "无权在环境「" + normalizeEnvKey(envKey) + "」触发该构建任务");
        }
    }

    public static String normalizeEnvKey(String envKey) {
        if (envKey == null || envKey.isBlank()) {
            return DEFAULT_ENV_KEY;
        }
        return envKey.trim().toLowerCase(Locale.ROOT);
    }

    private static Set<String> normalizeRoles(Set<String> roles) {
        if (roles == null || roles.isEmpty()) {
            return new LinkedHashSet<>(DEFAULT_ROLES);
        }
        Set<String> out = new LinkedHashSet<>();
        for (String role : roles) {
            if (role == null || role.isBlank()) {
                continue;
            }
            String upper = role.trim().toUpperCase(Locale.ROOT);
            if (!VALID_ROLES.contains(upper)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "非法项目角色：" + role);
            }
            out.add(upper);
        }
        return out;
    }

    private static boolean matchesAnyPattern(String jobPath, List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) {
            return true;
        }
        if (jobPath == null || jobPath.isBlank()) {
            return false;
        }
        String candidate = jobPath.trim();
        for (String pattern : patterns) {
            if (globMatches(pattern, candidate)) {
                return true;
            }
        }
        return false;
    }

    private static boolean globMatches(String glob, String text) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char ch = glob.charAt(i);
            if (ch == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    regex.append(".*");
                    i++;
                } else {
                    regex.append("[^/]*");
                }
            } else if (ch == '?') {
                regex.append("[^/]");
            } else if ("\\.^$+{}[]()|".indexOf(ch) >= 0) {
                regex.append('\\').append(ch);
            } else {
                regex.append(ch);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(text).matches();
    }

    private ProjectRef requireProject(String projectKey) {
        return projectIdentityPort.findActiveByKey(projectKey)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PROJECT_NOT_FOUND, ErrorCode.PROJECT_NOT_FOUND.message()));
    }

    private void requireMember(ProjectRef project, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, ErrorCode.ACCESS_TOKEN_MISSING.message());
        }
        if (principal.systemAdmin()) {
            return;
        }
        if (projectIdentityPort.roleOfProjectId(project.id(), principal.userId()) == null) {
            throw new BusinessException(ErrorCode.NOT_PROJECT_MEMBER, ErrorCode.NOT_PROJECT_MEMBER.message());
        }
    }

    private void requireCanManage(ProjectRef project, SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, ErrorCode.ACCESS_TOKEN_MISSING.message());
        }
        if (principal.systemAdmin()) {
            return;
        }
        ProjectRole role = projectIdentityPort.roleOfProjectId(project.id(), principal.userId());
        if (role != ProjectRole.ADMIN && role != ProjectRole.OWNER) {
            throw new BusinessException(ErrorCode.PROJECT_ROLE_INSUFFICIENT, ErrorCode.PROJECT_ROLE_INSUFFICIENT.message());
        }
    }
}
