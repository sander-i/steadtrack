// SPDX-License-Identifier: MIT
package com.steadtrack.stats.service;

/**
 * 单项目重建失败：携带已写入的审计结果，调用方可记录 FAILED 明细后继续其他项目。
 *
 * <p>异常本身不吞：cause 保留原始异常，调用方必须显式处理。</p>
 */
public class StatsRebuildFailure extends RuntimeException {

    private final transient RebuildOutcome outcome;

    public StatsRebuildFailure(RebuildOutcome outcome, Throwable cause) {
        super(cause == null ? outcome.errorSummary() : cause.getMessage(), cause);
        this.outcome = outcome;
    }

    public RebuildOutcome outcome() {
        return outcome;
    }
}