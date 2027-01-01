-- =============================================================================
-- regent 平台对接（2026-12-31 方案 §3.5 / T-03）：任务目标/思考等级、
-- 终态内容指纹、重试亲和、事件来源与去重、Idempotency-Key 幂等表、软指派列。
-- 全部为 expand-only 增量变更（error_code 仅放宽长度）。
-- =============================================================================

ALTER TABLE ai_job
    ADD COLUMN IF NOT EXISTS target_agent varchar(64),
    ADD COLUMN IF NOT EXISTS thinking_level varchar(16),
    ADD COLUMN IF NOT EXISTS terminal_kind varchar(16),
    ADD COLUMN IF NOT EXISTS terminal_request_hash char(64),
    ADD COLUMN IF NOT EXISTS terminal_at timestamptz,
    ADD COLUMN IF NOT EXISTS retry_affinity_node varchar(64),
    ADD COLUMN IF NOT EXISTS retry_affinity_count integer NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS assigned_node_name varchar(64),
    ADD COLUMN IF NOT EXISTS assigned_at timestamptz;

ALTER TABLE ai_job ALTER COLUMN error_code TYPE varchar(64);

COMMENT ON COLUMN ai_job.target_agent IS '任务目标 agentId（per-agent 软指派/aggregate 路由条件）';
COMMENT ON COLUMN ai_job.thinking_level IS '思考等级 off/low/medium/high；NULL=使用 agent 默认值';
COMMENT ON COLUMN ai_job.terminal_kind IS '首次终态类型：COMPLETE / FAIL（REGENT 终态幂等指纹组成）';
COMMENT ON COLUMN ai_job.terminal_request_hash IS '首次终态回执规范化 SHA-256 指纹';
COMMENT ON COLUMN ai_job.terminal_at IS '首次终态写入时间';
COMMENT ON COLUMN ai_job.retry_affinity_node IS '自动重试亲和节点（优先原节点领取）';
COMMENT ON COLUMN ai_job.retry_affinity_count IS '已连续自动重试次数（无 workspace 且 <3 时锁定亲和节点）';
COMMENT ON COLUMN ai_job.assigned_node_name IS '同 agent 多节点软指派目标节点；NULL=任意合格节点可领';
COMMENT ON COLUMN ai_job.assigned_at IS '最近一次软指派时间（轮询兜底排序用）';

CREATE INDEX IF NOT EXISTS idx_ai_job_assigned_agent
    ON ai_job (target_agent, status, created_at)
    WHERE status = 'QUEUED';

ALTER TABLE ai_job_event
    ADD COLUMN IF NOT EXISTS source varchar(16) NOT NULL DEFAULT 'PLATFORM',
    ADD COLUMN IF NOT EXISTS executor_seq integer;

COMMENT ON COLUMN ai_job_event.source IS '事件来源：PLATFORM（平台写入）/ EXECUTOR（regent 批量事件影子写入）';
COMMENT ON COLUMN ai_job_event.executor_seq IS '执行器原始 seq（用于 (job_id, executor_seq) 幂等去重）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_ai_job_event_executor_seq
    ON ai_job_event (job_id, executor_seq)
    WHERE executor_seq IS NOT NULL;

-- Idempotency-Key 去重（24h 窗口，按 (node_id, scope, key)）
CREATE TABLE IF NOT EXISTS ai_executor_idempotency (
    id             bigserial    PRIMARY KEY,
    node_id        bigint       NOT NULL DEFAULT 0,
    scope          varchar(48)  NOT NULL,
    idem_key       varchar(128) NOT NULL,
    request_hash   char(64)     NOT NULL,
    http_status    integer      NOT NULL,
    response_body  jsonb,
    created_at     timestamptz  NOT NULL DEFAULT now(),
    expires_at     timestamptz  NOT NULL,
    CONSTRAINT uk_ai_executor_idempotency UNIQUE (node_id, scope, idem_key)
);

CREATE INDEX IF NOT EXISTS idx_ai_executor_idempotency_expires
    ON ai_executor_idempotency (expires_at);

COMMENT ON TABLE ai_executor_idempotency IS 'REGENT 节点 Idempotency-Key 幂等响应缓存（按节点+端点+键去重，24h 过期）';

-- 对齐 regent 约定：自动重试默认 3 次（仅修改列默认值，不覆盖已有项目配置）
ALTER TABLE ai_project_config ALTER COLUMN max_retries SET DEFAULT 3;
