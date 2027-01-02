// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.event.WorkItemVerificationEvent;
import com.steadtrack.common.security.ProjectPermission;
import com.steadtrack.common.security.SteadTrackPrincipal;
import com.steadtrack.common.web.BadRequestException;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.ForbiddenException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.common.web.Paging;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.domain.StateCategory;
import com.steadtrack.project.domain.WorkflowState;
import com.steadtrack.project.repository.WorkflowStateMapper;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.workitem.domain.VerificationStatsRow;
import com.steadtrack.workitem.domain.WorkItem;
import com.steadtrack.workitem.domain.WorkItemVerification;
import com.steadtrack.workitem.domain.WorkItemVerificationViewRow;
import com.steadtrack.workitem.dto.VerificationCreateRequest;
import com.steadtrack.workitem.dto.VerificationResponse;
import com.steadtrack.workitem.dto.VerificationResultResponse;
import com.steadtrack.workitem.dto.VerificationStatsResponse;
import com.steadtrack.workitem.repository.WorkItemMapper;
import com.steadtrack.workitem.repository.WorkItemVerificationMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URISyntaxException;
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
 * BUG 修复验收（STEADTRACK-20）：提交结论、验证记录查询、项目级验收统计。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>仅 BUG，且当前状态必须是项目配置的验收状态（doing 类别 + verification=true）；</li>
 *   <li>验证人须具备 {@link ProjectPermission#VERIFY_ITEM}（MEMBER 及以上），
 *       平台管理员短路；</li>
 *   <li>四眼原则：项目 {@code bug_verification_four_eyes=true}（默认）时，
 *       当前负责人（修复人）不能自验；</li>
 *   <li>PASS → 项目默认 done 状态；FAIL → 默认 doing 状态（排除验收状态本身）；</li>
 *   <li>验证记录只追加，同时写 {@code work_item_event(field='verification')}。</li>
 * </ul>
 */
@Service
public class WorkItemVerificationService {

    private static final Logger log = LoggerFactory.getLogger(WorkItemVerificationService.class);

    private static final String PASS = "PASS";
    private static final String FAIL = "FAIL";
    private static final int MAX_PAGE = 100;

    private final WorkItemMapper workItemMapper;
    private final WorkItemVerificationMapper verificationMapper;
    private final WorkItemEventService eventService;
    private final WorkItemQueryService queryService;
    private final WorkflowStateMapper workflowStateMapper;
    private final UserQueryPort userQueryPort;
    private final ApplicationEventPublisher eventPublisher;

    public WorkItemVerificationService(WorkItemMapper workItemMapper,
            WorkItemVerificationMapper verificationMapper,
            WorkItemEventService eventService,
            WorkItemQueryService queryService,
            WorkflowStateMapper workflowStateMapper,
            UserQueryPort userQueryPort,
            ApplicationEventPublisher eventPublisher) {
        this.workItemMapper = workItemMapper;
        this.verificationMapper = verificationMapper;
        this.eventService = eventService;
        this.queryService = queryService;
        this.workflowStateMapper = workflowStateMapper;
        this.userQueryPort = userQueryPort;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 提交验收结论并流转状态。
     *
     * @param expectedVersion If-Match 解析出的版本号
     */
    @Transactional(rollbackFor = Exception.class)
    public VerificationResultResponse submit(String itemKey, long expectedVersion,
            VerificationCreateRequest request, SteadTrackPrincipal principal) {
        requirePrincipal(principal);
        if (request == null) {
            throw validation("请求体不能为空");
        }
        String conclusion = normalizeConclusion(request.conclusion());
        String environment = validateText(request.environment(), 128, "environment");
        String version = validateText(request.version(), 64, "version");
        String note = validateText(request.note(), 2000, "note");
        String evidenceUrl = validateEvidenceUrl(request.evidenceUrl());

        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        WorkItem item = context.item();
        Project project = context.project();
        queryService.requireMember(project);
        queryService.requirePermission(project, ProjectPermission.VERIFY_ITEM);
        queryService.requireActive(project);
        if (item.getDeletedAt() != null) {
            throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                    ErrorCode.WORK_ITEM_DELETED.message());
        }
        if (!"BUG".equals(item.getType())) {
            throw new BadRequestException(ErrorCode.VERIFICATION_TYPE_MISMATCH,
                    ErrorCode.VERIFICATION_TYPE_MISMATCH.message());
        }
        if (expectedVersion != versionOf(item)) {
            throw new ConflictException(ErrorCode.VERSION_CONFLICT,
                    "工作项已被他人修改，请刷新后重试");
        }

        WorkflowState currentState = workflowStateMapper.findById(item.getStateId(),
                project.getId());
        if (currentState == null || !Boolean.TRUE.equals(currentState.getVerification())) {
            throw new ConflictException(ErrorCode.VERIFICATION_NOT_PENDING,
                    ErrorCode.VERIFICATION_NOT_PENDING.message());
        }

        boolean fourEyes = !Boolean.FALSE.equals(project.getBugVerificationFourEyes());
        if (fourEyes && Objects.equals(item.getAssigneeId(), principal.userId())) {
            throw new ForbiddenException(ErrorCode.SELF_VERIFICATION_FORBIDDEN,
                    "四眼原则：修复人不能自验（项目设置可关闭）");
        }

        boolean passed = PASS.equals(conclusion);
        WorkflowState targetState = passed
                ? workflowStateMapper.findDefaultDoneState(project.getId())
                : workflowStateMapper.findDefaultDoingState(project.getId(), currentState.getId());
        if (targetState == null) {
            throw new ConflictException(ErrorCode.VERIFICATION_TARGET_STATE_MISSING,
                    passed ? "项目缺少可用的已完成状态" : "项目缺少可用的进行中状态");
        }

        OffsetDateTime enteredAt = verificationMapper.findLatestStateEnteredAt(item.getId(),
                currentState.getId());
        OffsetDateTime now = OffsetDateTime.now();
        if (enteredAt == null || enteredAt.isAfter(now)) {
            enteredAt = now;
        }
        long durationSeconds = Math.max(0, Duration.between(enteredAt, now).getSeconds());

        int affected = workItemMapper.updateStateWithVersion(item.getId(), expectedVersion,
                targetState.getId(), passed);
        if (affected == 0) {
            WorkItem latest = workItemMapper.findByIdIncludingDeleted(item.getId());
            if (latest == null) {
                throw new NotFoundException(ErrorCode.WORK_ITEM_NOT_FOUND,
                        ErrorCode.WORK_ITEM_NOT_FOUND.message());
            }
            if (latest.getDeletedAt() != null) {
                throw new NotFoundException(ErrorCode.WORK_ITEM_DELETED,
                        ErrorCode.WORK_ITEM_DELETED.message());
            }
            throw new ConflictException(ErrorCode.VERSION_CONFLICT,
                    "工作项已被他人修改，请刷新后重试");
        }

        WorkItemVerification verification = new WorkItemVerification();
        verification.setItemId(item.getId());
        verification.setProjectId(project.getId());
        verification.setVerifierId(principal.userId());
        verification.setConclusion(conclusion);
        verification.setEnvironment(environment);
        verification.setVerifiedVersion(version);
        verification.setNote(note);
        verification.setEvidenceUrl(evidenceUrl);
        verification.setStateId(currentState.getId());
        verification.setEnteredAt(enteredAt);
        verification.setDurationSeconds(durationSeconds);
        verification.setCreatedAt(now);
        verificationMapper.insert(verification);

        long actorId = principal.userId();
        eventService.append(item.getId(), "state_id", String.valueOf(item.getStateId()),
                String.valueOf(targetState.getId()), actorId);
        long eventId = eventService.append(item.getId(), "verification", null, conclusion,
                actorId);
        eventPublisher.publishEvent(new WorkItemVerificationEvent(item.getId(),
                project.getId(), item.getItemKey(), actorId, null, conclusion, note,
                verification.getId(), eventId, now));

        log.info("bug verified itemKey={} conclusion={} actorId={} targetState={}",
                item.getItemKey(), conclusion, actorId, targetState.getId());
        UserAuthSnapshot verifier = userQueryPort.findById(principal.userId());
        return new VerificationResultResponse(
                queryService.toResponse(item.getId()),
                toResponse(verification, verifier));
    }

    /**
     * 验证记录分页（时间倒序）；项目成员且具备 VIEW 可读。
     */
    public PageResult<VerificationResponse> list(String itemKey, int page, int size) {
        WorkItemQueryService.ItemContext context = queryService.requireContext(itemKey);
        queryService.requireMember(context.project());
        queryService.requirePermission(context.project(), ProjectPermission.VIEW);
        int safePage = Paging.page(page);
        int safeSize = Paging.size(size, MAX_PAGE);
        long itemId = context.item().getId();
        long total = verificationMapper.countByItemId(itemId);
        List<VerificationResponse> list = total == 0
                ? List.of()
                : verificationMapper.pageByItemId(itemId, safeSize,
                        (long) (safePage - 1) * safeSize).stream()
                        .map(WorkItemVerificationService::toResponse)
                        .toList();
        return new PageResult<>(list, total, safePage, safeSize);
    }

    /**
     * 项目级验收统计：通过率与平均验收时长（全量或按提交时间区间）。
     */
    public VerificationStatsResponse stats(String projectKey, OffsetDateTime from,
            OffsetDateTime toExclusive) {
        Project project = queryService.requireProject(projectKey);
        queryService.requireMember(project);
        queryService.requirePermission(project, ProjectPermission.VIEW);
        VerificationStatsRow row = verificationMapper.stats(project.getId(), from, toExclusive);
        long total = row == null || row.getTotal() == null ? 0 : row.getTotal();
        long passed = row == null || row.getPassed() == null ? 0 : row.getPassed();
        long failed = total - passed;
        BigDecimal passRate = total == 0 ? null
                : BigDecimal.valueOf(passed * 100.0 / total).setScale(2, RoundingMode.HALF_UP);
        BigDecimal avgHours = total == 0 || row == null || row.getAvgDurationSeconds() == null
                ? null
                : row.getAvgDurationSeconds().divide(BigDecimal.valueOf(3600), 2,
                        RoundingMode.HALF_UP);
        return new VerificationStatsResponse(total, passed, failed, passRate, avgHours);
    }

    // ------------------------------------------------------------------
    // 校验与转换
    // ------------------------------------------------------------------

    private static String normalizeConclusion(String raw) {
        if (raw == null) {
            throw validation("conclusion 不能为空");
        }
        String value = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!PASS.equals(value) && !FAIL.equals(value)) {
            throw validation("conclusion 只允许 PASS/FAIL");
        }
        return value;
    }

    private static String validateText(String raw, int maxLength, String field) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > maxLength) {
            throw validation(field + " 长度不能超过 " + maxLength);
        }
        return value;
    }

    private static String validateEvidenceUrl(String raw) {
        String value = validateText(raw, 1000, "evidenceUrl");
        if (value == null) {
            return null;
        }
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme();
            if (scheme == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null) {
                throw validation("evidenceUrl 只允许 http/https 链接");
            }
        } catch (URISyntaxException ex) {
            throw validation("evidenceUrl 不是合法 URL");
        }
        return value;
    }

    private static long versionOf(WorkItem item) {
        return item.getVersion() == null ? 0L : item.getVersion();
    }

    private static void requirePrincipal(SteadTrackPrincipal principal) {
        if (principal == null) {
            throw new ForbiddenException(ErrorCode.FORBIDDEN, "未登录");
        }
    }

    private static VerificationResponse toResponse(WorkItemVerificationViewRow row) {
        return new VerificationResponse(
                row.getId(),
                row.getVerifierId(),
                row.getVerifierName(),
                row.getVerifierAvatarUrl(),
                row.getConclusion(),
                row.getEnvironment(),
                row.getVerifiedVersion(),
                row.getNote(),
                row.getEvidenceUrl(),
                row.getStateId(),
                row.getEnteredAt(),
                row.getDurationSeconds() == null ? 0 : row.getDurationSeconds(),
                row.getCreatedAt());
    }

    private static VerificationResponse toResponse(WorkItemVerification entity,
            UserAuthSnapshot verifier) {
        return new VerificationResponse(
                entity.getId(),
                entity.getVerifierId(),
                verifier == null ? null : verifier.displayName(),
                verifier == null ? null : verifier.avatarUrl(),
                entity.getConclusion(),
                entity.getEnvironment(),
                entity.getVerifiedVersion(),
                entity.getNote(),
                entity.getEvidenceUrl(),
                entity.getStateId(),
                entity.getEnteredAt(),
                entity.getDurationSeconds() == null ? 0 : entity.getDurationSeconds(),
                entity.getCreatedAt());
    }

    private static BadRequestException validation(String message) {
        return new BadRequestException(ErrorCode.VALIDATION_FAILED, message);
    }
}
