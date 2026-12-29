// SPDX-License-Identifier: MIT
package com.steadtrack.ai.service;

import com.steadtrack.ai.domain.AiModels.Job;
import com.steadtrack.ai.domain.AiModels.JobStatus;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * AI 任务耗时与超时基准计算工具（STEADTRACK-64）。
 *
 * <p>用于在阶段超时判定、编排评论耗时输出以及任务详情耗时展示中统一扣除
 * {@link JobStatus#WAITING_APPROVAL} 人工审批及审批后重新排队等待时长，
 * 并在不修改数据库表结构的前提下复用 {@code ai_job.payload} 中的时间字段。</p>
 */
public final class AiJobTiming {

    static final ZoneOffset SHANGHAI = ZoneOffset.ofHours(8);

    /** 进入 WAITING_APPROVAL 状态的起始时间（ISO-8601），恢复执行领取后清除。 */
    public static final String KEY_APPROVAL_WAITING_SINCE = "approvalWaitingSince";

    /** 已累计结算的审批等待秒数（含审批等待及审批通过后待领取排队时长）。 */
    public static final String KEY_APPROVAL_WAITED_SECONDS = "approvalWaitedSeconds";

    /** 发布审批通过后执行器重新领取恢复执行的时间（ISO-8601）。 */
    public static final String KEY_RESUMED_AT = "resumedAt";

    /** 负责人确认发布合并的时间（ISO-8601）。 */
    public static final String KEY_APPROVED_AT = "approvedAt";

    /** 发起发布审批时的原执行器节点名称。 */
    public static final String KEY_APPROVAL_REQUESTED_BY_NODE = "approvalRequestedByNode";

    /** 目标节点不可用时的回退提示。 */
    public static final String KEY_TARGET_NODE_FALLBACK_REASON = "targetNodeFallbackReason";

    private AiJobTiming() {
    }

    /**
     * 清理上一阶段或上一任务的审批等待与恢复计时字段，避免被下一阶段或重试任务继承。
     */
    public static void clearApprovalTimingFields(Map<String, Object> payload) {
        if (payload == null) {
            return;
        }
        payload.remove(KEY_APPROVAL_WAITING_SINCE);
        payload.remove(KEY_APPROVAL_WAITED_SECONDS);
        payload.remove(KEY_RESUMED_AT);
        payload.remove(KEY_APPROVED_AT);
        payload.remove("approvedBy");
        payload.remove("approvalNote");
        payload.remove(KEY_APPROVAL_REQUESTED_BY_NODE);
        payload.remove(KEY_TARGET_NODE_FALLBACK_REASON);
    }

    /**
     * 解析任意对象为 {@link OffsetDateTime}；无效或空值返回 {@code null}。
     */
    public static OffsetDateTime parseOffsetDateTime(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof OffsetDateTime odt) {
            return odt;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    /**
     * 读取 {@code payload} 中已累计结算的审批等待秒数（非负）。
     */
    public static long accumulatedApprovalWaitedSeconds(Job job) {
        if (job == null) {
            return 0L;
        }
        return parseNonNegativeLong(job.payload().get(KEY_APPROVAL_WAITED_SECONDS));
    }

    /**
     * 推断任务当前进入审批等待的起点时间（优先取 payload，缺失时兼容存量待审批任务的 result.finishedAt 或 updatedAt）。
     */
    public static OffsetDateTime inferApprovalWaitingSince(Job job) {
        if (job == null) {
            return null;
        }
        OffsetDateTime fromPayload = parseOffsetDateTime(
                job.payload().get(KEY_APPROVAL_WAITING_SINCE));
        if (fromPayload != null) {
            return fromPayload;
        }
        OffsetDateTime fromResult = parseOffsetDateTime(job.result().get("finishedAt"));
        if (fromResult != null) {
            return fromResult;
        }
        return job.updatedAt();
    }

    /**
     * 计算截至指定时刻的总审批等待秒数（已累计结算 + 当前未结算审批暂停段）。
     */
    public static long totalApprovalWaitedSeconds(Job job, OffsetDateTime end) {
        if (job == null) {
            return 0L;
        }
        long accumulated = accumulatedApprovalWaitedSeconds(job);
        OffsetDateTime effectiveEnd = end == null ? OffsetDateTime.now(SHANGHAI) : end;
        OffsetDateTime activeWaitingSince = parseOffsetDateTime(
                job.payload().get(KEY_APPROVAL_WAITING_SINCE));
        if (activeWaitingSince == null && job.status() == JobStatus.WAITING_APPROVAL) {
            activeWaitingSince = inferApprovalWaitingSince(job);
        }
        if (activeWaitingSince != null && !effectiveEnd.isBefore(activeWaitingSince)) {
            long currentWait = Math.max(0L,
                    Duration.between(activeWaitingSince, effectiveEnd).getSeconds());
            return safeAdd(accumulated, currentWait);
        }
        return accumulated;
    }

    /**
     * 计算任务剔除审批等待后的有效执行耗时（秒）。
     *
     * <p>已结束任务以 {@code finishedAt} 为终点，未结束任务以当前时间为终点。</p>
     */
    public static Long elapsedSeconds(Job job) {
        if (job == null || job.startedAt() == null) {
            return null;
        }
        OffsetDateTime end = job.finishedAt() != null
                ? job.finishedAt() : OffsetDateTime.now(SHANGHAI);
        return elapsedSeconds(job, end);
    }

    /**
     * 计算截至 {@code end} 时刻、剔除审批等待后的有效执行耗时（秒）。
     */
    public static Long elapsedSeconds(Job job, OffsetDateTime end) {
        if (job == null || job.startedAt() == null) {
            return null;
        }
        OffsetDateTime effectiveEnd = end != null
                ? end
                : (job.finishedAt() != null ? job.finishedAt() : OffsetDateTime.now(SHANGHAI));
        long rawSeconds = Math.max(0L,
                Duration.between(job.startedAt(), effectiveEnd).getSeconds());
        long waited = totalApprovalWaitedSeconds(job, effectiveEnd);
        if (waited > 0L) {
            return Math.max(0L, rawSeconds - waited);
        }
        OffsetDateTime resumedAt = parseOffsetDateTime(job.payload().get(KEY_RESUMED_AT));
        if (resumedAt != null && resumedAt.isAfter(job.startedAt())
                && !effectiveEnd.isBefore(resumedAt)) {
            return Math.max(0L, Duration.between(resumedAt, effectiveEnd).getSeconds());
        }
        return rawSeconds;
    }

    /**
     * 计算 RUNNING 任务的超时基准时间（扣除了已结算审批等待时长；若仅记录了 {@code resumedAt} 则以 {@code resumedAt} 为准）。
     */
    public static OffsetDateTime timeoutBaseline(Job job) {
        if (job == null || job.startedAt() == null) {
            return null;
        }
        long accumulated = accumulatedApprovalWaitedSeconds(job);
        OffsetDateTime resumedAt = parseOffsetDateTime(job.payload().get(KEY_RESUMED_AT));
        if (accumulated > 0L) {
            OffsetDateTime adjusted = job.startedAt().plusSeconds(accumulated);
            if (resumedAt != null && adjusted.isAfter(resumedAt)) {
                return resumedAt;
            }
            return adjusted;
        }
        if (resumedAt != null && resumedAt.isAfter(job.startedAt())) {
            return resumedAt;
        }
        return job.startedAt();
    }

    /**
     * 判断任务在 {@code now} 时刻是否已达到阶段执行超时阈值。
     *
     * <p>处于 {@link JobStatus#WAITING_APPROVAL} 或非 {@link JobStatus#RUNNING} 状态的任务恒返回 {@code false}；
     * 恢复执行后已剔除审批等待时长，若实际执行时长再次达到 {@code timeoutSeconds} 仍正常判定超时。</p>
     */
    public static boolean isTimedOut(Job job, int timeoutSeconds, OffsetDateTime now) {
        if (job == null || job.status() != JobStatus.RUNNING || job.startedAt() == null
                || now == null) {
            return false;
        }
        OffsetDateTime baseline = timeoutBaseline(job);
        if (baseline == null) {
            return false;
        }
        int safeTimeout = Math.max(1, timeoutSeconds);
        return !baseline.plusSeconds(safeTimeout).isAfter(now);
    }

    private static long parseNonNegativeLong(Object raw) {
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof Number number) {
            return Math.max(0L, number.longValue());
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(text));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static long safeAdd(long left, long right) {
        if (left > Long.MAX_VALUE - right) {
            return Long.MAX_VALUE;
        }
        return left + right;
    }
}
