package com.steadtrack.execution.port;

import com.steadtrack.execution.model.TaskKind;
import com.steadtrack.execution.model.TaskStatus;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * 平台核心层调用异步执行层的门面端口（Phase 0 契约骨架）。
 */
public interface ExecutionTaskPort {

    /**
     * 异步任务提交命令。
     *
     * @param projectId 关联项目 ID（可空）
     * @param connectionKey 集成连接唯一键
     * @param envKey 目标环境标识（默认 {@code default}）
     * @param kind 任务类型
     * @param idempotencyKey 幂等键（可空）
     * @param payload 任务载荷
     * @param requestedBy 触发人用户 ID
     */
    record SubmitTaskCommand(
            Long projectId,
            String connectionKey,
            String envKey,
            TaskKind kind,
            String idempotencyKey,
            Map<String, Object> payload,
            Long requestedBy) {
    }

    /**
     * 异步任务只读摘要视图。
     *
     * @param taskKey 任务唯一键
     * @param status 当前状态
     * @param externalRunRef 外部运行引用（可空）
     * @param externalUrl 外部访问链接（可空）
     * @param createdAt 创建时间
     * @param finishedAt 完成时间（可空）
     */
    record TaskSummary(
            String taskKey,
            TaskStatus status,
            String externalRunRef,
            String externalUrl,
            Instant createdAt,
            Instant finishedAt) {
    }

    /**
     * 入队一个新的异步集成任务并立即返回摘要。
     *
     * @param command 提交命令
     * @return 任务摘要
     */
    TaskSummary submit(SubmitTaskCommand command);

    /**
     * 根据任务唯一键查询任务摘要。
     *
     * @param taskKey 任务唯一键
     * @return 存在时返回摘要，否则为空
     */
    Optional<TaskSummary> findByTaskKey(String taskKey);

    /**
     * 请求取消排队中或运行中的异步任务。
     *
     * @param taskKey 任务唯一键
     * @param requestedBy 请求人用户 ID
     */
    void requestCancel(String taskKey, Long requestedBy);
}
