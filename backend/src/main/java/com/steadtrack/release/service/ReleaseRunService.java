// SPDX-License-Identifier: MIT
package com.steadtrack.release.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.release.domain.JointIterationStatus;
import com.steadtrack.release.domain.ManifestRevisionStatus;
import com.steadtrack.release.domain.ReleaseEnums.PreviewStrategy;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseEventType;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunStatus;
import com.steadtrack.release.domain.ReleaseEnums.ReleaseRunType;
import com.steadtrack.release.domain.ReleaseEnums.RiskLevel;
import com.steadtrack.release.domain.ReleaseModels.JointIteration;
import com.steadtrack.release.domain.ReleaseModels.JointIterationEvent;
import com.steadtrack.release.domain.ReleaseModels.ManifestRevision;
import com.steadtrack.release.domain.ReleaseModels.ProjectReleasePolicy;
import com.steadtrack.release.domain.ReleaseModels.ReleaseRun;
import com.steadtrack.release.dto.ReleaseExecutorDtos.BuildVerifyResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ClaimReleaseRunRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ClaimReleaseRunResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PrecheckResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.PublishResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunCompleteRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunCompleteResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunEventRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunFailRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunFailResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunHeartbeatRequest;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ReleaseRunHeartbeatResponse;
import com.steadtrack.release.dto.ReleaseExecutorDtos.ResolveResult;
import com.steadtrack.release.dto.ReleaseExecutorDtos.RollbackResult;
import com.steadtrack.release.repository.ReleaseQueueRepository;
import com.steadtrack.release.repository.ReleaseQueueRepository.ExecutorNodeAuthInfo;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 联合迭代发布执行器原子运行队列服务。
 *
 * <p>负责处理无状态执行器的 {@code claim / heartbeat / events / complete / fail} 全协议：</p>
 * <ul>
 *   <li>执行器 Bearer Token 认证、节点级 {@code pg_advisory_xact_lock} 并发抢占锁与
 *       {@code allow_release_runs} 准入校验；</li>
 *   <li>支持 {@code SHARED_SLOT_LOCK} 共享预发环境串行槽位互斥；</li>
 *   <li>严格校验 {@code attemptKey} 防止过期租约回传覆盖新尝试；</li>
 *   <li>{@code complete} 先推进领域状态再置 {@code SUCCEEDED}，若领域断言失败（如 {@code 9008} 树哈希失配）
 *       则在独立 {@code REQUIRES_NEW} 事务中将运行标记为 {@code FAILED}，绝不虚标成功；</li>
 *   <li>对执行器回传的日志、摘要与结构化负载进行统一敏感凭据脱敏。</li>
 * </ul>
 */
@Service
public class ReleaseRunService {

    private static final Logger log = LoggerFactory.getLogger(ReleaseRunService.class);
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String DEFAULT_EVENT_TYPE = "RELEASE_RUN_EVENT";
    private static final String DEFAULT_FAIL_CODE = "RELEASE_RUN_FAILED";
    private static final String DEFAULT_FAIL_MESSAGE = "发布原子执行作业运行失败";
    private static final String DEFAULT_TIMEZONE = "Asia/Shanghai";
    private static final Pattern WINDOW_PATTERN =
            Pattern.compile("^(\\d{2}):(\\d{2})\\s*-\\s*(\\d{2}):(\\d{2})$");
    private static final Set<String> NON_RETRYABLE_ERROR_CODES = Set.of(
            "BRANCH_PROTECTED", "TREE_SHA_MISMATCH", "BASE_SHA_DRIFT");
    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(token|secret|password|passwd|credential|authorization|api[_-]?key|private[_-]?key)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER_VALUE_PATTERN =
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern PRIVATE_TOKEN_VALUE_PATTERN =
            Pattern.compile("(?i)(PRIVATE-TOKEN\\s*[:=]\\s*)[^\\s,;\"']+");
    private static final Pattern KNOWN_SECRET_PREFIX_PATTERN =
            Pattern.compile("(glpat-[A-Za-z0-9_-]+|ghp_[A-Za-z0-9]+|gho_[A-Za-z0-9]+|github_pat_[A-Za-z0-9_]+|sk-[A-Za-z0-9_-]+)");
    private static final Pattern URL_CREDENTIALS_PATTERN =
            Pattern.compile("(https?://)([^/:\\s]+):([^@\\s]+)@");

    private final ReleaseQueueRepository repository;
    private final PublishQueueService publishQueueService;
    private final ReleaseRollbackService rollbackService;
    private final ReleasePrecheckService releasePrecheckService;
    private final ConflictResolutionService conflictResolutionService;
    private final ObjectMapper objectMapper;
    private final int leaseSeconds;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate requiresNewTxTemplate;

    /**
     * 主构造函数（Spring 自动装配）。
     */
    @Autowired
    public ReleaseRunService(
            ReleaseQueueRepository repository,
            PublishQueueService publishQueueService,
            ReleaseRollbackService rollbackService,
            ReleasePrecheckService releasePrecheckService,
            ConflictResolutionService conflictResolutionService,
            ObjectMapper objectMapper,
            @Value("${steadtrack.release.lease-seconds:${steadtrack.ai.lease-seconds:60}}")
            int leaseSeconds,
            @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.publishQueueService = publishQueueService;
        this.rollbackService = rollbackService;
        this.releasePrecheckService = releasePrecheckService;
        this.conflictResolutionService = conflictResolutionService;
        this.objectMapper = objectMapper;
        this.leaseSeconds = Math.max(10, leaseSeconds);
        if (transactionManager != null) {
            TransactionTemplate required = new TransactionTemplate(transactionManager);
            required.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.txTemplate = required;
            TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
            requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTxTemplate = requiresNew;
        } else {
            this.txTemplate = null;
            this.requiresNewTxTemplate = null;
        }
    }

    /**
     * 兼容构造器（供无显式事务管理器的单元测试直接调用）。
     */
    public ReleaseRunService(
            ReleaseQueueRepository repository,
            PublishQueueService publishQueueService,
            ReleaseRollbackService rollbackService,
            ReleasePrecheckService releasePrecheckService,
            ConflictResolutionService conflictResolutionService,
            ObjectMapper objectMapper,
            int leaseSeconds) {
        this(repository, publishQueueService, rollbackService, releasePrecheckService,
                conflictResolutionService, objectMapper, leaseSeconds, null);
    }

    // ------------------------------------------------------------------
    // 执行器认证与准入策略
    // ------------------------------------------------------------------

    /**
     * 解析并校验执行器 {@code Authorization: Bearer <nodeToken>} 身份。
     *
     * @param authorizationHeader HTTP Authorization 请求头
     * @return 认证通过的执行器节点快照
     */
    public ExecutorNodeAuthInfo authenticateExecutor(String authorizationHeader) {
        String header = trimToNull(authorizationHeader);
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, "缺少执行器 Bearer Token");
        }
        String rawToken = header.substring(BEARER_PREFIX.length()).trim();
        if (rawToken.isEmpty()) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_MISSING, "执行器 Bearer Token 为空");
        }
        ExecutorNodeAuthInfo node = repository.findExecutorNodeByTokenHash(sha256Hex(rawToken))
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID,
                        "执行器令牌无效"));
        if ("DISABLED".equalsIgnoreCase(node.status())) {
            throw new BusinessException(ErrorCode.ACCESS_TOKEN_INVALID, "执行器节点已禁用");
        }
        return node;
    }

    /**
     * 校验执行节点是否允许领取联合迭代发布原子作业（含 {@code allow_release_runs} 与并发/时间窗口策略）。
     *
     * @param node 执行器节点信息
     * @param now 当前时刻
     * @return {@code true} 表示允许领取
     */
    public boolean isReleaseRunsAllowed(ExecutorNodeAuthInfo node, Instant now) {
        if (node == null || node.name() == null || node.name().isBlank()) {
            return false;
        }
        if ("DISABLED".equalsIgnoreCase(node.status())
                || "OFFLINE".equalsIgnoreCase(node.manualOverride())) {
            return false;
        }
        if (node.drainMode() || !node.allowReleaseRuns()) {
            return false;
        }
        if (isInboxQueueMode(node.runtimeConfig())) {
            return false;
        }
        if (!isRuntimeConfigReleaseRunsAllowed(node.runtimeConfig())) {
            return false;
        }
        if (!isWithinScheduleWindow(node.scheduleWindow(), node.scheduleTimezone(),
                now == null ? Instant.now() : now)) {
            return false;
        }
        int maxConcurrency = Math.max(1, node.maxConcurrency());
        long running = repository.countRunningJobsOnNode(node.name());
        return running < maxConcurrency;
    }

    // ------------------------------------------------------------------
    // 调度协议实现：claim / heartbeat / events / complete / fail
    // ------------------------------------------------------------------

    /**
     * 领取一个待执行的发布原子作业并授予租约。
     *
     * <p>包含节点级事务 Advisory Lock 串行化并发抢占与 {@code SHARED_SLOT_LOCK} 共享预发槽位互斥。</p>
     *
     * @param authorizationHeader Bearer 认证头
     * @param request 领取筛选条件（可空）
     * @return 领取到的运行作业响应（无待执行作业或节点不允许领取时返回空）
     */
    @Transactional(rollbackFor = Exception.class)
    public Optional<ClaimReleaseRunResponse> claim(String authorizationHeader,
            ClaimReleaseRunRequest request) {
        ExecutorNodeAuthInfo node = authenticateExecutor(authorizationHeader);
        // 节点级并发抢占锁，避免同节点多并发请求超配额领取
        repository.lockExecutorNode(node.id());
        if (!isReleaseRunsAllowed(node, Instant.now())) {
            return Optional.empty();
        }
        repository.reclaimExpiredRunLeases();
        List<ReleaseRunType> supportedTypes = request == null ? null : request.supportedRunTypes();
        List<Long> projectIds = request == null ? null : request.projectIds();

        Optional<ReleaseRun> claimable =
                repository.findClaimableRunForUpdate(supportedTypes, projectIds);
        if (claimable.isEmpty()) {
            return Optional.empty();
        }
        ReleaseRun candidate = claimable.get();
        // 二次防线：SHARED_SLOT_LOCK 模式下先获取项目级预发槽位锁再复核，彻底消除多节点并发抢占竞态
        if (candidate.getRunType() == ReleaseRunType.RELEASE_BUILD_VERIFY) {
            ProjectReleasePolicy policy = repository.findProjectReleasePolicy(
                    candidate.getProjectId());
            if (policy != null
                    && policy.getPreviewStrategy() == PreviewStrategy.SHARED_SLOT_LOCK) {
                repository.lockPreviewSlot(candidate.getProjectId());
                if (repository.hasRunningBuildVerifyInProject(candidate.getProjectId())) {
                    return Optional.empty();
                }
            }
        }

        Optional<ReleaseRun> marked =
                repository.markRunRunning(candidate.getId(), node.name(), leaseSeconds);
        if (marked.isEmpty()) {
            return Optional.empty();
        }
        ReleaseRun running = marked.get();
        String projectKey = repository.findProjectById(running.getProjectId())
                .map(ReleaseQueueRepository.ProjectInfo::key)
                .orElse("");
        Map<String, Object> payload = running.getPayload() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(running.getPayload());

        return Optional.of(new ClaimReleaseRunResponse(
                running.getId(),
                running.getRunType(),
                running.getJointIterationId(),
                "JI-" + running.getJointIterationId(),
                running.getRevisionId(),
                running.getRevision(),
                running.getProjectId(),
                projectKey,
                running.getAttempt(),
                running.getLeaseExpiresAt(),
                payload));
    }

    /**
     * 心跳续租并查询取消信号。
     *
     * @param runId 作业 ID
     * @param authorizationHeader Bearer 认证头
     * @param request 心跳载荷（可空）
     * @return 心跳响应
     */
    public ReleaseRunHeartbeatResponse heartbeat(long runId, String authorizationHeader,
            ReleaseRunHeartbeatRequest request) {
        ExecutorNodeAuthInfo node = authenticateExecutor(authorizationHeader);
        return executeInTxWithBranchRetry(() -> {
            ReleaseRun run = lockAndRequireRunningOwner(runId, node);
            ReleaseRun renewed = repository.renewRunLease(run.getId(), node.name(), leaseSeconds)
                    .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_RUN_LEASE_CONFLICT,
                            "发布运行作业 " + runId + " 租约已失效"));
            return new ReleaseRunHeartbeatResponse(
                    renewed.getId(),
                    renewed.isCancelRequested(),
                    renewed.getLeaseExpiresAt());
        });
    }

    /**
     * 上报执行过程中的结构化审计事件并同步续租（自动脱敏事件消息与载荷）。
     *
     * @param runId 作业 ID
     * @param authorizationHeader Bearer 认证头
     * @param request 事件载荷
     * @return 心跳续租响应
     */
    public ReleaseRunHeartbeatResponse event(long runId, String authorizationHeader,
            ReleaseRunEventRequest request) {
        ExecutorNodeAuthInfo node = authenticateExecutor(authorizationHeader);
        return executeInTxWithBranchRetry(() -> {
            ReleaseRun run = lockAndRequireRunningOwner(runId, node);

            String eventType = normalizeEventType(request == null ? null : request.eventType());
            String message = trimToNull(request == null ? null : request.message());
            if (message == null) {
                message = eventType;
            }
            JointIterationEvent event = new JointIterationEvent();
            event.setJointIterationId(run.getJointIterationId());
            event.setRevisionId(run.getRevisionId());
            event.setRevision(run.getRevision());
            event.setProjectId(run.getProjectId());
            event.setEventType(eventType);
            event.setMessage(truncate(sanitizeText(message), 4000));
            event.setData(sanitizeMap(request == null ? null : request.data()));
            repository.appendEvent(event);

            ReleaseRun renewed = repository.renewRunLease(run.getId(), node.name(), leaseSeconds)
                    .orElse(run);
            return new ReleaseRunHeartbeatResponse(
                    run.getId(),
                    renewed.isCancelRequested(),
                    renewed.getLeaseExpiresAt());
        });
    }

    /**
     * 上报作业成功完成，严格校验 {@code attemptKey} 与先推进状态后落库 {@code SUCCEEDED}；
     * 若领域推进抛出业务异常（如 {@code 9008} 树哈希失配），则在独立事务中记录 {@code FAILED} 并抛出异常。
     *
     * @param runId 作业 ID
     * @param authorizationHeader Bearer 认证头
     * @param request 完成回调载荷
     * @return 完成响应
     */
    public ReleaseRunCompleteResponse complete(long runId, String authorizationHeader,
            ReleaseRunCompleteRequest request) {
        ExecutorNodeAuthInfo node = authenticateExecutor(authorizationHeader);
        Map<String, Object> sanitizedResult = sanitizeMap(
                request == null ? null : request.result());
        if (request != null && request.summary() != null) {
            sanitizedResult.putIfAbsent("summary", sanitizeText(request.summary()));
        }
        if (request != null && request.logTail() != null) {
            sanitizedResult.put("logTail", sanitizeText(request.logTail()));
        }
        String providedAttemptKey = request == null ? null : request.attemptKey();

        try {
            return executeInTxWithBranchRetry(() -> {
                ReleaseRun run = lockRunInOrder(runId);
                validateAttemptKey(run, providedAttemptKey);

                if (run.getStatus().isTerminal()) {
                    ManifestRevision rev = repository.findRevision(run.getRevisionId()).orElse(null);
                    return new ReleaseRunCompleteResponse(
                            run.getId(),
                            run.getStatus(),
                            run.getRunType(),
                            run.getJointIterationId(),
                            run.getRevision(),
                            rev == null ? run.getStatus().name() : rev.getStatus().name(),
                            true);
                }

                requireRunningOwner(run, node);
                // 先执行业务状态推进；仅成功返回后才标记 run 为 SUCCEEDED
                String nextState = applyRunSuccess(run, sanitizedResult);
                repository.finishRun(runId, ReleaseRunStatus.SUCCEEDED, sanitizedResult, null, null);

                return new ReleaseRunCompleteResponse(
                        run.getId(),
                        ReleaseRunStatus.SUCCEEDED,
                        run.getRunType(),
                        run.getJointIterationId(),
                        run.getRevision(),
                        nextState,
                        false);
            });
        } catch (BusinessException ex) {
            // 若在状态推进期间抛出业务异常（例如 9008 树哈希失配），原事务已回滚，需在独立 REQUIRES_NEW 事务标记 FAILED
            markRunFailedInNewTx(runId, sanitizedResult, ex);
            throw ex;
        }
    }

    /**
     * 上报作业执行失败；严格校验 {@code attemptKey}，不可重试错误直接进入终态失败。
     *
     * @param runId 作业 ID
     * @param authorizationHeader Bearer 认证头
     * @param request 失败回调载荷
     * @return 失败响应
     */
    public ReleaseRunFailResponse fail(long runId, String authorizationHeader,
            ReleaseRunFailRequest request) {
        ExecutorNodeAuthInfo node = authenticateExecutor(authorizationHeader);
        return executeInTxWithBranchRetry(() -> {
            ReleaseRun run = lockRunInOrder(runId);
            validateAttemptKey(run, request == null ? null : request.attemptKey());

            if (run.getStatus().isTerminal()) {
                return new ReleaseRunFailResponse(
                        run.getId(),
                        run.getStatus(),
                        run.getRunType(),
                        run.getAttempt(),
                        null,
                        true);
            }

            requireRunningOwner(run, node);
            String errorCode = Optional.ofNullable(
                            trimToNull(request == null ? null : request.errorCode()))
                    .orElse(DEFAULT_FAIL_CODE);
            String errorMessage = Optional.ofNullable(
                            trimToNull(sanitizeText(request == null ? null : request.errorMessage())))
                    .orElse(DEFAULT_FAIL_MESSAGE);

            boolean retryable = request == null || request.retryable() == null || request.retryable();
            if (NON_RETRYABLE_ERROR_CODES.contains(errorCode.toUpperCase(Locale.ROOT))) {
                retryable = false;
            }

            Map<String, Object> result = sanitizeMap(request == null ? null : request.result());
            if (request != null && request.logTail() != null) {
                result.put("logTail", sanitizeText(request.logTail()));
            }

            repository.finishRun(runId, ReleaseRunStatus.FAILED, result,
                    truncate(errorCode, 48), truncate(errorMessage, 4000));
            applyRunFailure(run, errorCode, errorMessage, retryable);

            return new ReleaseRunFailResponse(
                    run.getId(),
                    ReleaseRunStatus.FAILED,
                    run.getRunType(),
                    run.getAttempt(),
                    null,
                    false);
        });
    }

    // ------------------------------------------------------------------
    // 作业完成/失败内部状态推进
    // ------------------------------------------------------------------

    private void markRunFailedInNewTx(long runId, Map<String, Object> sanitizedResult,
            BusinessException ex) {
        // 仅针对已领取 RUNNING 且因领域校验失败（如树哈希失配）抛异常的场景置 FAILED，不干扰租约/attempt 冲突异常
        if (ex.getErrorCode() == ErrorCode.RELEASE_RUN_NOT_FOUND
                || ex.getErrorCode() == ErrorCode.RELEASE_RUN_LEASE_CONFLICT
                || ex.getErrorCode() == ErrorCode.CONCURRENT_MODIFICATION) {
            return;
        }
        executeInRequiresNewTxWithBranchRetry(() -> {
            ReleaseRun run = lockRunInOrder(runId);
            if (!run.getStatus().isTerminal()) {
                String errCode = truncate(ex.getErrorCode().name(), 48);
                String errMsg = truncate(sanitizeText(ex.getMessage()), 4000);
                repository.finishRun(runId, ReleaseRunStatus.FAILED, sanitizedResult,
                        errCode, errMsg);
                if (run.getRunType() == ReleaseRunType.RELEASE_PUBLISH) {
                    publishQueueService.handlePublishRunFailed(
                            run.getJointIterationId(), run.getRevisionId(),
                            errCode, errMsg, run.getCreatedBy());
                }
            }
            return null;
        });
    }

    private String applyRunSuccess(ReleaseRun run, Map<String, Object> result) {
        return switch (run.getRunType()) {
            case RELEASE_PRECHECK -> handlePrecheckCompleted(run, result);
            case RELEASE_RESOLVE -> handleResolveCompleted(run, result);
            case RELEASE_BUILD_VERIFY -> handleBuildVerifyCompleted(run, result);
            case RELEASE_PUBLISH -> {
                PublishResult pub = objectMapper.convertValue(result, PublishResult.class);
                publishQueueService.completePublishFromExecutor(
                        run.getJointIterationId(), run.getRevisionId(), pub, run.getCreatedBy());
                yield JointIterationStatus.PUBLISHED.name();
            }
            case RELEASE_ROLLBACK -> {
                RollbackResult rb = objectMapper.convertValue(result, RollbackResult.class);
                rollbackService.completeRollback(
                        run.getJointIterationId(),
                        rb == null ? null : rb.rollbackCommitSha(),
                        rb == null ? null : rb.rollbackTag(),
                        rb == null ? null : rb.restoredArtifactRef(),
                        rb == null ? null : rb.summary(),
                        run.getCreatedBy());
                yield JointIterationStatus.ROLLED_BACK.name();
            }
        };
    }

    private String handlePrecheckCompleted(ReleaseRun run, Map<String, Object> result) {
        PrecheckResult precheck = objectMapper.convertValue(result, PrecheckResult.class);
        JointIteration ji = repository.findJointIteration(run.getJointIterationId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        RiskLevel previousFrozenRisk = repository.findRevision(run.getRevisionId())
                .map(ManifestRevision::getInheritedBaselineRiskLevel)
                .orElse(RiskLevel.LOW);

        ManifestRevision updatedRev = releasePrecheckService.applyPrecheckResult(
                run.getRevisionId(), precheck, run.getCreatedBy());

        if (ji.getStatus() == JointIterationStatus.QUEUED
                && updatedRev.getStatus() != ManifestRevisionStatus.BUILDING) {
            publishQueueService.applyAutoReverifyOutcome(
                    ji.getId(), updatedRev.getId(), false,
                    updatedRev.getRiskLevel(), previousFrozenRisk, run.getCreatedBy());
            return JointIterationStatus.ACTIVE.name();
        }
        return updatedRev.getStatus().name();
    }

    private String handleResolveCompleted(ReleaseRun run, Map<String, Object> result) {
        ResolveResult res = objectMapper.convertValue(result, ResolveResult.class);
        String resolutionKey = res == null ? null : trimToNull(res.resolutionKey());
        if (resolutionKey == null && run.getPayload() != null) {
            Object fromPayload = run.getPayload().get("resolutionKey");
            if (fromPayload != null) {
                resolutionKey = trimToNull(String.valueOf(fromPayload));
            }
        }
        conflictResolutionService.applyResolveResult(
                run.getRevisionId(), resolutionKey, res, run.getCreatedBy());
        JointIteration freshJi = repository.findJointIteration(run.getJointIterationId())
                .orElse(null);
        if (freshJi != null) {
            ManifestRevision currentRev = repository
                    .findRevisionByNumber(freshJi.getId(), freshJi.getCurrentRevision())
                    .orElse(null);
            if (currentRev != null) {
                return currentRev.getStatus().name();
            }
        }
        return ManifestRevisionStatus.CREATED.name();
    }

    private String handleBuildVerifyCompleted(ReleaseRun run, Map<String, Object> result) {
        BuildVerifyResult verify = objectMapper.convertValue(result, BuildVerifyResult.class);
        JointIteration ji = repository.findJointIteration(run.getJointIterationId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        ManifestRevision rev = repository.lockRevision(run.getRevisionId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_REVISION_NOT_FOUND));

        boolean passed = verify != null && verify.passed()
                && trimToNull(verify.verifiedTreeSha()) != null;
        Map<String, Object> validationReport = verify != null && verify.validationReport() != null
                ? new LinkedHashMap<>(verify.validationReport()) : new LinkedHashMap<>();
        if (verify != null) {
            validationReport.put("containsDbMigration", verify.containsDbMigration());
            if (verify.detectedRollbackMode() != null) {
                validationReport.put("detectedRollbackMode", verify.detectedRollbackMode().name());
            }
        }

        // 从专用列读取原冻结基线风险等级，确保与 suggested_risk_level 严格隔离
        RiskLevel baselineRisk = Optional.ofNullable(rev.getInheritedBaselineRiskLevel())
                .orElse(RiskLevel.LOW);

        if (passed) {
            repository.updateRevisionBuildVerifyResult(
                    rev.getId(),
                    ManifestRevisionStatus.READY,
                    verify.integrationBranch(),
                    verify.integrationHeadSha(),
                    verify.verifiedTreeSha(),
                    verify.mrIid(),
                    verify.mrUrl(),
                    verify.artifactRef(),
                    verify.previewUrl(),
                    validationReport,
                    null);
            appendEvent(ji, rev, ReleaseEventType.BUILD_VERIFY_PASSED, run.getCreatedBy(),
                    "r" + rev.getRevision() + " 只读集成分支构建与预发验证通过（treeSha: "
                            + abbreviate(verify.verifiedTreeSha()) + "）",
                    Map.of("verifiedTreeSha", verify.verifiedTreeSha(),
                            "artifactRef", nullToEmpty(verify.artifactRef())));

            if (ji.getStatus() == JointIterationStatus.QUEUED) {
                RiskLevel newRisk = verify.containsDbMigration()
                        ? RiskLevel.max(rev.getRiskLevel(), RiskLevel.HIGH)
                        : rev.getRiskLevel();
                publishQueueService.applyAutoReverifyOutcome(
                        ji.getId(), rev.getId(), true, newRisk, baselineRisk,
                        run.getCreatedBy());
                return JointIterationStatus.QUEUED.name();
            }
            return ManifestRevisionStatus.READY.name();
        }

        String summary = verify != null && verify.summary() != null
                ? verify.summary() : "构建或预发验证未通过";
        repository.updateRevisionBuildVerifyResult(
                rev.getId(),
                ManifestRevisionStatus.VALIDATION_FAILED,
                verify == null ? null : verify.integrationBranch(),
                verify == null ? null : verify.integrationHeadSha(),
                verify == null ? null : verify.verifiedTreeSha(),
                verify == null ? null : verify.mrIid(),
                verify == null ? null : verify.mrUrl(),
                verify == null ? null : verify.artifactRef(),
                verify == null ? null : verify.previewUrl(),
                validationReport,
                summary);
        appendEvent(ji, rev, ReleaseEventType.BUILD_VERIFY_FAILED, run.getCreatedBy(),
                "r" + rev.getRevision() + " 集成构建/验证失败：" + summary,
                Map.of());

        if (ji.getStatus() == JointIterationStatus.QUEUED) {
            publishQueueService.applyAutoReverifyOutcome(
                    ji.getId(), rev.getId(), false, rev.getRiskLevel(),
                    baselineRisk, run.getCreatedBy());
            return JointIterationStatus.ACTIVE.name();
        }
        return ManifestRevisionStatus.VALIDATION_FAILED.name();
    }

    private void applyRunFailure(ReleaseRun run, String errorCode, String errorMessage,
            boolean retryable) {
        switch (run.getRunType()) {
            case RELEASE_PUBLISH -> publishQueueService.handlePublishRunFailed(
                    run.getJointIterationId(), run.getRevisionId(),
                    errorCode, errorMessage, run.getCreatedBy());
            case RELEASE_ROLLBACK -> rollbackService.handleRollbackRunFailed(
                    run.getJointIterationId(), run.getRevisionId(),
                    errorCode, errorMessage, run.getCreatedBy());
            case RELEASE_BUILD_VERIFY -> {
                JointIteration ji = repository.findJointIteration(run.getJointIterationId())
                        .orElse(null);
                repository.updateRevisionStatus(run.getRevisionId(),
                        ManifestRevisionStatus.VALIDATION_FAILED, errorMessage);
                if (ji != null && ji.getStatus() == JointIterationStatus.QUEUED) {
                    ManifestRevision rev = repository.findRevision(run.getRevisionId())
                            .orElse(null);
                    RiskLevel baselineRisk = rev == null ? RiskLevel.LOW
                            : Optional.ofNullable(rev.getInheritedBaselineRiskLevel())
                                    .orElse(RiskLevel.LOW);
                    publishQueueService.applyAutoReverifyOutcome(
                            ji.getId(), run.getRevisionId(), false,
                            rev == null ? RiskLevel.MEDIUM : rev.getRiskLevel(),
                            baselineRisk,
                            run.getCreatedBy());
                } else if (ji != null) {
                    appendEvent(ji, null, ReleaseEventType.BUILD_VERIFY_FAILED, run.getCreatedBy(),
                            "构建验证作业失败 [" + errorCode + "]：" + errorMessage,
                            Map.of("errorCode", errorCode, "retryable", retryable));
                }
            }
            case RELEASE_PRECHECK -> {
                JointIteration ji = repository.findJointIteration(run.getJointIterationId())
                        .orElse(null);
                repository.updateRevisionStatus(run.getRevisionId(),
                        ManifestRevisionStatus.VALIDATION_FAILED, errorMessage);
                if (ji != null && ji.getStatus() == JointIterationStatus.QUEUED) {
                    ManifestRevision rev = repository.findRevision(run.getRevisionId())
                            .orElse(null);
                    RiskLevel baselineRisk = rev == null ? RiskLevel.LOW
                            : Optional.ofNullable(rev.getInheritedBaselineRiskLevel())
                                    .orElse(RiskLevel.LOW);
                    publishQueueService.applyAutoReverifyOutcome(
                            ji.getId(), run.getRevisionId(), false,
                            rev == null ? RiskLevel.MEDIUM : rev.getRiskLevel(),
                            baselineRisk,
                            run.getCreatedBy());
                }
            }
            case RELEASE_RESOLVE -> repository.updateRevisionStatus(run.getRevisionId(),
                    ManifestRevisionStatus.CONFLICT, errorMessage);
        }
    }

    // ------------------------------------------------------------------
    // 锁序、attemptKey 校验与脱敏辅助
    // ------------------------------------------------------------------

    private ReleaseRun lockAndRequireRunningOwner(long runId, ExecutorNodeAuthInfo node) {
        ReleaseRun run = lockRunInOrder(runId);
        requireRunningOwner(run, node);
        return run;
    }

    /**
     * 严格遵循全模块唯一全局锁序（覆盖全部 {@code ReleaseRunType}）：
     * {@code lockBranchPublishQueue(projectId, normalizeBaseRef(baseRef)) -> joint_iteration -> joint_iteration_revision -> joint_iteration_run}。
     *
     * <p>若在无锁探测与行锁之间发生分支并发变更，立即抛出内部重试异常触发事务回滚并重试，
     * 绝不在持有行锁时反向获取另一个分支队列锁。</p>
     */
    private ReleaseRun lockRunInOrder(long runId) {
        ReleaseRun snapshot = repository.findRun(runId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_RUN_NOT_FOUND,
                        "发布执行作业 " + runId + " 不存在"));
        JointIteration jiProbe = repository.findJointIteration(snapshot.getJointIterationId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String expectedBaseRef = ManifestRevisionRules.normalizeBaseRef(jiProbe.getBaseRef());
        repository.lockBranchPublishQueue(jiProbe.getProjectId(), expectedBaseRef);

        JointIteration ji = repository.lockJointIteration(snapshot.getJointIterationId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_NOT_FOUND));
        String actualBaseRef = ManifestRevisionRules.normalizeBaseRef(ji.getBaseRef());
        if (ji.getProjectId() != jiProbe.getProjectId()
                || !expectedBaseRef.equals(actualBaseRef)) {
            throw new BranchChangedDuringLockException(
                    "联合迭代集目标分支发生并发变更，回滚当前行锁后按新分支重锁");
        }
        repository.lockRevision(snapshot.getRevisionId());
        return repository.lockRun(runId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RELEASE_RUN_NOT_FOUND,
                        "发布执行作业 " + runId + " 不存在"));
    }

    private static void validateAttemptKey(ReleaseRun run, String providedAttemptKey) {
        String expected = "run-" + run.getId() + "-attempt-" + run.getAttempt();
        String provided = trimToNull(providedAttemptKey);
        if (provided == null || !expected.equals(provided)) {
            throw new BusinessException(ErrorCode.CONCURRENT_MODIFICATION,
                    "执行器 attemptKey 不匹配，拒绝过期或无效租约回传（期望 " + expected + "）");
        }
    }

    private static void requireRunningOwner(ReleaseRun run, ExecutorNodeAuthInfo node) {
        if (run.getStatus() != ReleaseRunStatus.RUNNING) {
            throw new BusinessException(ErrorCode.RELEASE_RUN_LEASE_CONFLICT,
                    "发布作业当前状态为 " + run.getStatus() + "，不在执行中");
        }
        if (node == null || node.name() == null
                || !node.name().equals(run.getLeaseOwner())) {
            throw new BusinessException(ErrorCode.RELEASE_RUN_LEASE_CONFLICT,
                    "发布作业租约不属于当前执行器节点");
        }
    }

    private static Map<String, Object> sanitizeMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            if (SENSITIVE_KEY_PATTERN.matcher(key).find()) {
                sanitized.put(key, "***");
            } else {
                sanitized.put(key, sanitizeValue(entry.getValue()));
            }
        }
        return sanitized;
    }

    private static Object sanitizeValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String str) {
            return sanitizeText(str);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> nested = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    nested.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            return sanitizeMap(nested);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(ReleaseRunService::sanitizeValue).toList();
        }
        return value;
    }

    private static String sanitizeText(String raw) {
        if (raw == null) {
            return null;
        }
        String out = BEARER_VALUE_PATTERN.matcher(raw).replaceAll("$1***");
        out = PRIVATE_TOKEN_VALUE_PATTERN.matcher(out).replaceAll("$1***");
        out = KNOWN_SECRET_PREFIX_PATTERN.matcher(out).replaceAll("***");
        out = URL_CREDENTIALS_PATTERN.matcher(out).replaceAll("$1$2:***@");
        return out;
    }

    private <T> T executeInTxWithBranchRetry(Supplier<T> action) {
        boolean externalTxActive = TransactionSynchronizationManager.isActualTransactionActive();
        int maxAttempts = externalTxActive ? 1 : 3;
        return executeWithBranchRetry(maxAttempts, () -> executeInTx(action));
    }

    private <T> T executeInRequiresNewTxWithBranchRetry(Supplier<T> action) {
        return executeWithBranchRetry(3, () -> executeInRequiresNewTx(action));
    }

    private <T> T executeWithBranchRetry(int maxAttempts, Supplier<T> txCall) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return txCall.get();
            } catch (BranchChangedDuringLockException ex) {
                if (attempt >= maxAttempts) {
                    throw new BusinessException(ErrorCode.CONCURRENT_MODIFICATION,
                            "联合迭代集目标分支发生并发变更，请重试");
                }
                log.info("联合迭代集目标分支在加锁期间并发变更，执行第 {}/{} 次重试",
                        attempt, maxAttempts);
            }
        }
        throw new BusinessException(ErrorCode.CONCURRENT_MODIFICATION,
                "联合迭代集目标分支发生并发变更，请重试");
    }

    private <T> T executeInTx(Supplier<T> action) {
        if (txTemplate != null) {
            return txTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private <T> T executeInRequiresNewTx(Supplier<T> action) {
        if (requiresNewTxTemplate != null) {
            return requiresNewTxTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private static final class BranchChangedDuringLockException extends RuntimeException {
        private BranchChangedDuringLockException(String message) {
            super(message);
        }
    }

    private static boolean isInboxQueueMode(Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null || runtimeConfig.isEmpty()) {
            return false;
        }
        Object mode = runtimeConfig.get("executionMode");
        return mode instanceof String s && "inbox-queue".equalsIgnoreCase(s.trim());
    }

    private static boolean isRuntimeConfigReleaseRunsAllowed(Map<String, Object> runtimeConfig) {
        if (runtimeConfig == null || runtimeConfig.isEmpty()) {
            return true;
        }
        for (String key : List.of(
                "releaseRunsEnabled", "mergeRunsEnabled", "allowReleaseRuns", "allowMergeRuns")) {
            if (!runtimeConfig.containsKey(key)) {
                continue;
            }
            Boolean parsed = parseBooleanFlag(runtimeConfig.get(key));
            if (parsed != null) {
                return parsed;
            }
        }
        Object allowedStages = runtimeConfig.get("allowedStages");
        return !(allowedStages instanceof Collection<?> stages && !stages.isEmpty());
    }

    private static Boolean parseBooleanFlag(Object raw) {
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            if ("true".equalsIgnoreCase(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static boolean isWithinScheduleWindow(String scheduleWindow, String timezone,
            Instant now) {
        if (scheduleWindow == null || scheduleWindow.isBlank()
                || "ALL".equalsIgnoreCase(scheduleWindow.trim())
                || "24X7".equalsIgnoreCase(scheduleWindow.trim())
                || "00:00-24:00".equals(scheduleWindow.trim())) {
            return true;
        }
        Matcher matcher = WINDOW_PATTERN.matcher(scheduleWindow.trim());
        if (!matcher.matches()) {
            return true;
        }
        int startMin = Integer.parseInt(matcher.group(1)) * 60
                + Integer.parseInt(matcher.group(2));
        int endMin = Integer.parseInt(matcher.group(3)) * 60
                + Integer.parseInt(matcher.group(4));
        if (startMin == endMin) {
            return true;
        }
        ZoneId zoneId = ZoneId.of(timezone == null || timezone.isBlank()
                ? DEFAULT_TIMEZONE : timezone.trim());
        LocalTime localTime = ZonedDateTime.ofInstant(now, zoneId).toLocalTime();
        int currentMin = localTime.getHour() * 60 + localTime.getMinute();
        if (startMin < endMin) {
            return currentMin >= startMin && currentMin < endMin;
        }
        return currentMin >= startMin || currentMin < endMin;
    }

    private void appendEvent(JointIteration ji, ManifestRevision rev, String eventType,
            Long actorId, String message, Map<String, Object> data) {
        JointIterationEvent event = new JointIterationEvent();
        event.setJointIterationId(ji.getId());
        event.setRevisionId(rev == null ? null : rev.getId());
        event.setRevision(rev == null ? null : rev.getRevision());
        event.setProjectId(ji.getProjectId());
        event.setEventType(eventType);
        event.setActorId(actorId);
        event.setMessage(message);
        event.setData(data == null ? Map.of() : data);
        repository.appendEvent(event);
    }

    private static String normalizeEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_EVENT_TYPE;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9_]", "_");
        while (normalized.startsWith("_")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()) {
            return DEFAULT_EVENT_TYPE;
        }
        return truncate(normalized, 48);
    }

    private static String sha256Hex(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static String abbreviate(String sha) {
        if (sha == null) {
            return "null";
        }
        return sha.length() <= 10 ? sha : sha.substring(0, 10);
    }
}
