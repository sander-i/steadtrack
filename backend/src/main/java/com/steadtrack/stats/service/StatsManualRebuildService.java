// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.ConflictException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.project.api.StatsProjectPort;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.config.StatsProperties;
import com.steadtrack.stats.dto.RebuildProjectResult;
import com.steadtrack.stats.dto.StatsRebuildResponse;
import com.steadtrack.stats.repository.StatsRebuildRepository;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 手动重建（{@code POST /api/v1/admin/stats/rebuild}）：同步执行，返回时已完成。
 *
 * <p>复用同一把 advisory lock；拿不到锁 → 409 + 5020。项目逐个独立事务重建，
 * 单个失败记录 FAILED 并继续，HTTP 仍返回 202。</p>
 */
@Service
public class StatsManualRebuildService {

    private static final Logger log = LoggerFactory.getLogger(StatsManualRebuildService.class);

    private final StatsProjectPort projectPort;
    private final StatsRebuildService rebuildService;
    private final StatsRebuildRepository repository;
    private final StatsAdvisoryLock advisoryLock;
    private final StatsProperties properties;

    public StatsManualRebuildService(StatsProjectPort projectPort,
            StatsRebuildService rebuildService, StatsRebuildRepository repository,
            StatsAdvisoryLock advisoryLock, StatsProperties properties) {
        this.projectPort = projectPort;
        this.rebuildService = rebuildService;
        this.repository = repository;
        this.advisoryLock = advisoryLock;
        this.properties = properties;
    }

    /**
     * 执行手动重建。
     *
     * @param projectKey 可选；空白表示全部 ACTIVE 项目，指定时允许归档项目
     */
    public StatsRebuildResponse rebuild(String projectKey) {
        List<ProjectRef> projects = resolveProjects(projectKey);
        StatsRebuildResponse response = advisoryLock.tryRun(() -> execute(projects))
                .orElseThrow(() -> new ConflictException(ErrorCode.STATS_REBUILD_RUNNING,
                        ErrorCode.STATS_REBUILD_RUNNING.message()));
        log.info("manual stats rebuild done projects={}", response.projects().size());
        return response;
    }

    private List<ProjectRef> resolveProjects(String projectKey) {
        if (projectKey == null || projectKey.isBlank()) {
            return projectPort.activeProjectsFor(0L, true);
        }
        ProjectRef project = projectPort.findByKey(projectKey.trim());
        if (project == null) {
            throw new NotFoundException(ErrorCode.PROJECT_NOT_FOUND,
                    ErrorCode.PROJECT_NOT_FOUND.message());
        }
        return List.of(project);
    }

    private StatsRebuildResponse execute(List<ProjectRef> projects) {
        int calcVersion = repository.currentCalcVersion();
        YearMonth to = YearMonth.from(LocalDate.now(StatsAccessService.SHANGHAI));
        YearMonth from = to.minusMonths(properties.getRebuildMonths());
        List<RebuildProjectResult> results = new ArrayList<>(projects.size());
        for (ProjectRef project : projects) {
            results.add(rebuildOne(project, from, to));
        }
        return new StatsRebuildResponse(calcVersion, List.copyOf(results));
    }

    private RebuildProjectResult rebuildOne(ProjectRef project, YearMonth from, YearMonth to) {
        try {
            RebuildOutcome outcome = rebuildService.rebuildProject(project, from, to,
                    StatsRebuildService.TRIGGER_MANUAL);
            return toResult(outcome);
        } catch (StatsRebuildFailure failure) {
            return toResult(failure.outcome());
        } catch (RuntimeException ex) {
            // 审计行创建前失败（如连接不可用）：仍按 FAILED 明细返回，继续其他项目。
            log.error("manual stats rebuild failed before audit project={}", project.key(), ex);
            return new RebuildProjectResult(project.key(), project.name(), 0L, 0L, "FAILED");
        }
    }

    private static RebuildProjectResult toResult(RebuildOutcome outcome) {
        return new RebuildProjectResult(outcome.projectKey(), outcome.projectName(),
                outcome.intervalRows(), outcome.durationMs(), outcome.success() ? "OK" : "FAILED");
    }
}