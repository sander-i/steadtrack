// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

import com.steadtrack.stats.repository.StatsRebuildRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 单项目状态区间全量重建（架构设计 §6.4.4）。
 *
 * <p>{@code DELETE + INSERT ... SELECT} 必须在同一事务：报表读方在 MVCC 下
 * 只会看到旧数据或新数据，不会看到空表。</p>
 */
@Service
public class IntervalRebuildService {

    private final StatsRebuildRepository repository;
    private final TransactionTemplate transactionTemplate;

    public IntervalRebuildService(StatsRebuildRepository repository,
            TransactionTemplate transactionTemplate) {
        this.repository = repository;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 重建单项目全部区间。
     *
     * @return 写入的区间行数
     */
    public int rebuildProject(long projectId, int calcVersion) {
        Integer rows = transactionTemplate.execute(status -> {
            repository.deleteIntervals(projectId);
            return repository.rebuildIntervals(projectId, calcVersion);
        });
        return rows == null ? 0 : rows;
    }
}