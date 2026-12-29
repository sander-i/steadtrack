// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.domain.AiModels.ProjectConfig;
import com.steadtrack.ai.domain.AiModels.ProjectConfigMode;
import com.steadtrack.ai.repository.AiRepository;
import com.steadtrack.ai.repository.AiRepository.ScheduleCandidate;
import com.steadtrack.ai.service.AiJobService.ScheduledTriggerResult;
import com.steadtrack.project.domain.Project;
import com.steadtrack.project.repository.ProjectMapper;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Cron 定时自动触发调度服务（STEADTRACK-34）。
 *
 * <p>按项目生效配置枚举窗口内命中的秒级槽位，先以数据库唯一键领取槽位（跨实例/重启/同秒
 * 幂等），再扫描候选工作项并逐项在独立事务中触发；单工作项失败只计入失败数，不中断其他
 * 工作项与项目。</p>
 */
@Service
public class AiScheduleService {

    private static final Logger log = LoggerFactory.getLogger(AiScheduleService.class);
    private static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    private final AiProperties properties;
    private final AiRepository repository;
    private final AiConfigService configService;
    private final AiJobService jobService;
    private final AiAuditService auditService;
    private final ProjectMapper projectMapper;
    private final AiRuntimeSettings runtimeSettings;

    public AiScheduleService(AiProperties properties, AiRepository repository,
            AiConfigService configService, AiJobService jobService, AiAuditService auditService,
            ProjectMapper projectMapper, AiRuntimeSettings runtimeSettings) {
        this.properties = properties;
        this.repository = repository;
        this.configService = configService;
        this.jobService = jobService;
        this.auditService = auditService;
        this.projectMapper = projectMapper;
        this.runtimeSettings = runtimeSettings;
    }

    /** 处理 [fromInclusive, toInclusive] 内的所有项目 Cron 槽位。 */
    public ScheduleWindowResult runWindow(Instant fromInclusive, Instant toInclusive) {
        if (!properties.isEnabled() || !runtimeSettings.scheduleEnabled()
                || fromInclusive == null || toInclusive == null
                || fromInclusive.isAfter(toInclusive)) {
            return ScheduleWindowResult.ZERO;
        }
        int claimedRuns = 0;
        int triggered = 0;
        int skipped = 0;
        int failed = 0;
        int maxSlots = Math.max(1, runtimeSettings.scheduleMaxSlotsPerProject());
        for (Project project : projectMapper.findActive()) {
            try {
                ProjectRunTotals totals = processProject(project, fromInclusive, toInclusive,
                        maxSlots);
                claimedRuns += totals.claimedRuns();
                triggered += totals.triggered();
                skipped += totals.skipped();
                failed += totals.failed();
            } catch (Exception ex) {
                log.warn("ai schedule project failed projectId={} error={}", project.getId(),
                        ex.getClass().getSimpleName());
            }
        }
        return new ScheduleWindowResult(claimedRuns, triggered, skipped, failed);
    }

    /** 仅处理指定秒级时点（测试与补偿调用）。 */
    public ScheduleWindowResult runAt(Instant slot) {
        return runWindow(slot, slot);
    }

    private ProjectRunTotals processProject(Project project, Instant fromInclusive,
            Instant toInclusive, int maxSlots) {
        ProjectConfig config = configService.effectiveProjectConfig(project.getId());
        if (config == null || !config.enabled() || !config.cronEnabled()) {
            return ProjectRunTotals.ZERO;
        }
        List<Instant> slots = AiCronSupport.slotsBetween(config.cronExpression(), fromInclusive,
                toInclusive, maxSlots);
        if (slots.isEmpty()) {
            return ProjectRunTotals.ZERO;
        }
        ProjectConfigMode configSource = config.configMode() == null
                ? ProjectConfigMode.CUSTOM : config.configMode();
        int claimedRuns = 0;
        int triggered = 0;
        int skipped = 0;
        int failed = 0;
        for (Instant slot : slots) {
            Optional<Long> claimed;
            try {
                claimed = repository.claimScheduleRun(project.getId(), slot,
                        config.cronExpression(), configSource);
            } catch (Exception ex) {
                log.warn("ai schedule claim failed projectId={} slot={} error={}",
                        project.getId(), slot, ex.getClass().getSimpleName());
                failed++;
                continue;
            }
            if (claimed.isEmpty()) {
                continue;
            }
            claimedRuns++;
            RunTotals totals = executeRun(project.getId(), slot, config.cronExpression(),
                    configSource, claimed.get());
            triggered += totals.triggered();
            skipped += totals.skipped();
            failed += totals.failed();
        }
        return new ProjectRunTotals(claimedRuns, triggered, skipped, failed);
    }

    private RunTotals executeRun(long projectId, Instant slot, String cronExpression,
            ProjectConfigMode configSource, long runId) {
        int candidateCount = 0;
        int triggered = 0;
        int skipped = 0;
        int failed = 0;
        String status = "COMPLETED";
        String errorMessage = null;
        List<String> failures = new ArrayList<>();
        try {
            List<ScheduleCandidate> candidates = repository.findScheduleCandidates(projectId);
            candidateCount = candidates.size();
            for (ScheduleCandidate candidate : candidates) {
                if ("BUG".equalsIgnoreCase(candidate.type()) && !candidate.bugSafeConfirmed()) {
                    skipped++;
                    continue;
                }
                try {
                    ScheduledTriggerResult result = jobService.triggerScheduled(projectId,
                            candidate.itemId(), slot, cronExpression, runId);
                    if (result.triggered()) {
                        triggered++;
                    } else {
                        skipped++;
                    }
                } catch (Exception ex) {
                    if (isAlreadyExists(ex)) {
                        skipped++;
                    } else {
                        failed++;
                        failures.add(candidate.itemKey() + "：" + safeError(ex));
                        log.warn("ai schedule item failed projectId={} runId={} itemKey={} error={}",
                                projectId, runId, candidate.itemKey(),
                                ex.getClass().getSimpleName());
                    }
                }
            }
            if (failed > 0) {
                status = "FAILED";
                errorMessage = summarizeFailures(failures);
            }
        } catch (Exception ex) {
            status = "FAILED";
            errorMessage = "定时调度执行异常：" + safeError(ex);
            log.warn("ai schedule run failed projectId={} runId={} slot={} error={}",
                    projectId, runId, slot, ex.getClass().getSimpleName());
        }

        try {
            repository.finishScheduleRun(runId, status, candidateCount, triggered, skipped,
                    failed, errorMessage);
        } catch (Exception ex) {
            log.warn("ai schedule run finish failed projectId={} runId={} error={}",
                    projectId, runId, ex.getClass().getSimpleName());
        }
        appendRunAudit(projectId, runId, slot, cronExpression, configSource, status,
                candidateCount, triggered, skipped, failed, errorMessage);
        return new RunTotals(triggered, skipped, failed);
    }

    private void appendRunAudit(long projectId, long runId, Instant slot, String cronExpression,
            ProjectConfigMode configSource, String status, int candidateCount, int triggered,
            int skipped, int failed, String errorMessage) {
        try {
            OffsetDateTime slotAt = OffsetDateTime.ofInstant(slot, SHANGHAI);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("runId", runId);
            data.put("projectId", projectId);
            data.put("scheduledSlot", slotAt.toString());
            data.put("cronExpression", cronExpression);
            data.put("configSource", configSource == null ? null : configSource.name());
            data.put("status", status);
            data.put("candidateCount", candidateCount);
            data.put("triggeredCount", triggered);
            data.put("skippedCount", skipped);
            data.put("failedCount", failed);
            if (errorMessage != null) {
                data.put("errorMessage", errorMessage);
            }
            String message = "定时调度执行" + ("COMPLETED".equals(status) ? "完成" : "存在失败")
                    + "（槽位 " + slotAt + "，候选 " + candidateCount + "，触发 " + triggered
                    + "，跳过 " + skipped + "，失败 " + failed + "）";
            auditService.appendConfigEvent(projectId, "SCHEDULE_RUN", message, data);
        } catch (Exception ex) {
            log.warn("ai schedule audit append failed projectId={} runId={} error={}",
                    projectId, runId, ex.getClass().getSimpleName());
        }
    }

    private static boolean isAlreadyExists(Throwable ex) {
        if (ex instanceof DuplicateKeyException) {
            return true;
        }
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth < 8) {
            String message = current.getMessage();
            if (message != null && (message.contains("uk_ai_job_scheduled_start_item")
                    || message.contains("idempotency"))) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    private static String safeError(Throwable ex) {
        String message = ex.getMessage();
        String simple = ex.getClass().getSimpleName();
        if (message == null || message.isBlank()) {
            return simple;
        }
        String flattened = message.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (flattened.length() > 180) {
            flattened = flattened.substring(0, 180);
        }
        return simple + ": " + flattened;
    }

    private static String summarizeFailures(List<String> failures) {
        if (failures.isEmpty()) {
            return null;
        }
        String joined = String.join("；", failures);
        return joined.length() > 480 ? joined.substring(0, 480) : joined;
    }

    private record RunTotals(int triggered, int skipped, int failed) {
    }

    private record ProjectRunTotals(int claimedRuns, int triggered, int skipped, int failed) {
        private static final ProjectRunTotals ZERO = new ProjectRunTotals(0, 0, 0, 0);
    }

    /** 窗口调度结果摘要。 */
    public record ScheduleWindowResult(int claimedRuns, int triggered, int skipped, int failed) {
        public static final ScheduleWindowResult ZERO = new ScheduleWindowResult(0, 0, 0, 0);
    }
}
