package com.steadtrack.integration.core.audit;

/**
 * 集成调用审计记录接收端口。
 *
 * <p>核心内核保持零 DB 依赖，由上层持久化模块实现该端口将脱敏后的审计记录写入数据库或日志管道。</p>
 */
@FunctionalInterface
public interface AuditRecordSink {

    /** 空实现，用于测试或未挂载审计存储的运行环境。 */
    AuditRecordSink NOOP = entry -> { };

    /**
     * 写入一条脱敏后的集成调用审计记录。
     *
     * @param entry 审计记录载荷
     */
    void record(AuditRecord entry);

    /**
     * 集成出站调用审计记录值对象（所有字段严禁包含明文凭据）。
     *
     * @param traceId 链路追踪 ID
     * @param connectionId 连接主键 ID，可为 {@code null}
     * @param projectId 关联项目 ID，可为 {@code null}
     * @param domain 提供方领域标识
     * @param vendor 提供方厂商标识
     * @param operation 操作名称
     * @param httpMethod HTTP 方法
     * @param targetPathRedacted 脱敏后的目标路径与查询参数
     * @param httpStatus 上游 HTTP 状态码，无则为 {@code null}
     * @param outcome 调用结果（{@code SUCCESS}/{@code RETRY}/{@code RATE_LIMITED}/{@code CIRCUIT_OPEN}/{@code FAILED}）
     * @param durationMs 调用耗时（毫秒）
     * @param errorKind 错误分类名称，成功时为 {@code null}
     * @param actorId 操作用户 ID，可为 {@code null}
     */
    record AuditRecord(
            String traceId,
            Long connectionId,
            Long projectId,
            String domain,
            String vendor,
            String operation,
            String httpMethod,
            String targetPathRedacted,
            Integer httpStatus,
            String outcome,
            long durationMs,
            String errorKind,
            Long actorId
    ) {
    }
}
