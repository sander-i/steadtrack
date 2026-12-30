// SPDX-License-Identifier: MIT
package com.steadtrack.stats.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 统计模块配置（架构设计 §6.7）。
 *
 * <p>{@code steadtrack.stats.rebuild-months} 默认 24，由 compose 环境变量
 * {@code STEADTRACK_STATS_REBUILD_MONTHS} 注入（relaxed binding）。夜间任务与手动
 * 重建都重算「当前月 - rebuildMonths 至当前月」的日快照。</p>
 */
@Component
@ConfigurationProperties(prefix = "steadtrack.stats")
public class StatsProperties {

    /** 日快照回溯月数（含当前月）；1..120。 */
    private int rebuildMonths = 24;

    /** 单次 CSV 导出的最大数据行数；超过返回 5011。 */
    private int maxExportRows = 100_000;

    public int getRebuildMonths() {
        return rebuildMonths;
    }

    public void setRebuildMonths(int rebuildMonths) {
        this.rebuildMonths = Math.min(Math.max(1, rebuildMonths), 120);
    }

    public int getMaxExportRows() {
        return maxExportRows;
    }

    public void setMaxExportRows(int maxExportRows) {
        this.maxExportRows = Math.min(Math.max(1, maxExportRows), 1_000_000);
    }
}