// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.util.TraceIds;
import com.steadtrack.project.api.StatsProjectPort;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.config.StatsProperties;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 统计定时任务（架构设计 §6.7）。
 *
 * <ul>
 *   <li>每日 02:30 Asia/Shanghai：全量重建 ACTIVE 项目区间 + 重算「当前月-24 至当前月」
 *       日快照；单项目失败写 FAILED 后继续；</li>
 *   <li>每小时 :05：先重建区间，再 upsert 当日快照；</li>
 *   <li>两任务共用 {@code hashtext('steadtrack:stats:rebuild')} 会话级锁，拿不到直接 WARN 跳过。</li>
 * </ul>
 */
@Component
public class StatsJobScheduler {

    private static final Logger log = LoggerFactory.getLogger(StatsJobScheduler.class);

    private final StatsProjectPort projectPort;
    private final StatsRebuildService rebuildService;
    private final StatsAdvisoryLock advisoryLock;
    private final StatsProperties properties;

    public StatsJobScheduler(StatsProjectPort projectPort, StatsRebuildService rebuildService,
            StatsAdvisoryLock advisoryLock, StatsProperties properties) {
        this.projectPort = projectPort;
        this.rebuildService = rebuildService;
        this.advisoryLock = advisoryLock;
        this.properties = properties;
    }

    /**
     * 夜间全量重建（仅 ACTIVE 且未删除项目，评审决策 D-07）。
     */
    @Scheduled(cron = "0 30 2 * * *", zone = "Asia/Shanghai")
    public void nightlyFullRebuild() {
        boolean acquired = advisoryLock.tryRun(() -> {
            runNightly();
            return Boolean.TRUE;
        }).isPresent();
        if (!acquired) {
            log.warn("stats nightly rebuild skipped: another run in progress");
        }
    }

    /**
     * 每小时刷新：先重建区间，再算当日快照（否则当日状态变更进不了区间表）。
     */
    @Scheduled(cron = "0 5 * * * *", zone = "Asia/Shanghai")
    public void hourlyRefresh() {
        boolean acquired = advisoryLock.tryRun(() -> {
            runHourly();
            return Boolean.TRUE;
        }).isPresent();
        if (!acquired) {
            log.warn("stats hourly refresh skipped: another run in progress");
        }
    }

    private void runNightly() {
        withJobTraceId("job-stats-nightly-", () -> {
            LocalDate today = LocalDate.now(StatsAccessService.SHANGHAI);
            YearMonth to = YearMonth.from(today);
            YearMonth from = to.minusMonths(properties.getRebuildMonths());
            List<ProjectRef> projects = projectPort.activeProjectsFor(0L, true);
            log.info("stats nightly rebuild start projects={} range={}..{}", projects.size(), from,
                    to);
            for (ProjectRef project : projects) {
                try {
                    rebuildService.rebuildProject(project, from, to,
                            StatsRebuildService.TRIGGER_NIGHTLY);
                } catch (RuntimeException ex) {
                    // 单项目失败不影响其他项目；审计行已由 StatsRebuildService 写 FAILED。
                    log.error("stats nightly rebuild failed project={}", project.key(), ex);
                }
            }
        });
    }

    private void runHourly() {
        withJobTraceId("job-stats-hourly-", () -> {
            LocalDate today = LocalDate.now(StatsAccessService.SHANGHAI);
            List<ProjectRef> projects = projectPort.activeProjectsFor(0L, true);
            log.debug("stats hourly refresh start projects={} day={}", projects.size(), today);
            for (ProjectRef project : projects) {
                try {
                    rebuildService.refreshProject(project, today,
                            StatsRebuildService.TRIGGER_HOURLY);
                } catch (RuntimeException ex) {
                    log.error("stats hourly refresh failed project={}", project.key(), ex);
                }
            }
        });
    }

    /**
     * 定时任务没有 HTTP 请求上下文，按架构 §9.4 注入 {@code job-stats-<ts>} traceId，
     * 保证任务日志可串联；结束后清理 MDC，避免调度线程复用串号。
     */
    private static void withJobTraceId(String prefix, Runnable action) {
        MDC.put(TraceIds.MDC_KEY, prefix + System.currentTimeMillis());
        try {
            action.run();
        } finally {
            MDC.remove(TraceIds.MDC_KEY);
        }
    }
}