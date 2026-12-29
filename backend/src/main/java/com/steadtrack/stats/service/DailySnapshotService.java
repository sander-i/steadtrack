// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.stats.repository.StatsRebuildRepository;
import java.time.LocalDate;
import java.time.YearMonth;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 日快照重建（架构设计 §6.5）：按日桶与区间求交，三种 item_type 全量行，
 * {@code INSERT ... ON CONFLICT (stat_date, project_id, item_type) DO UPDATE} 幂等。
 */
@Service
public class DailySnapshotService {

    private final StatsRebuildRepository repository;

    public DailySnapshotService(StatsRebuildRepository repository) {
        this.repository = repository;
    }

    /**
     * 重算 {@code [from 月初, to 月末]} 的日快照（含首尾月）。
     */
    @Transactional(rollbackFor = Exception.class)
    public int rebuildRange(long projectId, YearMonth from, YearMonth to, int calcVersion) {
        YearMonth safeFrom = from.isAfter(to) ? to : from;
        LocalDate fromDate = safeFrom.atDay(1);
        LocalDate toDate = to.atEndOfMonth();
        return repository.upsertDaily(projectId, fromDate, toDate, calcVersion);
    }

    /**
     * 重算单个自然日（每小时任务刷新当日）。
     */
    @Transactional(rollbackFor = Exception.class)
    public int upsertDay(long projectId, LocalDate day, int calcVersion) {
        return repository.upsertDaily(projectId, day, day, calcVersion);
    }
}