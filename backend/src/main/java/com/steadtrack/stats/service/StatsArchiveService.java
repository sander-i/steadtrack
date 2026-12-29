// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.project.api.StatsArchiveHook;
import com.steadtrack.project.api.StatsProjectPort;
import com.steadtrack.project.api.StatsProjectPort.ProjectRef;
import com.steadtrack.stats.repository.StatsRebuildRepository;
import java.time.LocalDate;
import java.time.YearMonth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 归档前置钩子（评审决策 D-07）：归档前对项目做一次最终全量统计重建。
 *
 * <p>区间全量 + 日快照全量（最早工作项创建月 ~ 当前月）。归档置
 * {@code ARCHIVED} 后项目不再参与夜间任务，统计数据冻结。</p>
 *
 * <p>本实现是 {@link StatsArchiveHook} 唯一 Bean（P2 的空实现已删除）。</p>
 */
@Service
public class StatsArchiveService implements StatsArchiveHook {

    private static final Logger log = LoggerFactory.getLogger(StatsArchiveService.class);

    private final StatsProjectPort projectPort;
    private final StatsRebuildService rebuildService;
    private final StatsRebuildRepository repository;

    public StatsArchiveService(StatsProjectPort projectPort, StatsRebuildService rebuildService,
            StatsRebuildRepository repository) {
        this.projectPort = projectPort;
        this.rebuildService = rebuildService;
        this.repository = repository;
    }

    @Override
    public void rebuildBeforeArchive(long projectId, String projectKey) {
        YearMonth to = YearMonth.from(LocalDate.now(StatsAccessService.SHANGHAI));
        YearMonth earliest = repository.earliestItemMonth(projectId).orElse(to);
        YearMonth from = earliest.isAfter(to) ? to : earliest;
        ProjectRef project = projectPort.findByKey(projectKey);
        if (project == null) {
            // 防御：归档入口已校验项目存在；这里只用于日志与审计。
            project = new ProjectRef(projectId, projectKey, projectKey, "ACTIVE");
        }
        log.info("stats final rebuild before archive project={} range={}..{}", projectKey,
                from, to);
        // 失败向上传播：最终重建失败则不归档，避免归档后统计缺失且无法再自动重建。
        rebuildService.rebuildProject(project, from, to, StatsRebuildService.TRIGGER_ARCHIVE);
    }
}