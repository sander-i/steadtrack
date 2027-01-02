-- =============================================================================
-- regent 平台对接（2026-12-31 方案 §3.5 / T-02）：节点方言、class 分类、
-- token 轮换宽限、agent 注册表、可复用接入码兑换归属表。
-- 全部为 expand-only 增量变更，旧数据默认 LEGACY，旧查询语义不变。
-- =============================================================================

ALTER TABLE ai_executor_node
    ADD COLUMN IF NOT EXISTS api_protocol varchar(16) NOT NULL DEFAULT 'LEGACY',
    ADD COLUMN IF NOT EXISTS agent_class varchar(16),
    ADD COLUMN IF NOT EXISTS previous_token_hash char(64),
    ADD COLUMN IF NOT EXISTS previous_token_expires_at timestamptz,
    ADD COLUMN IF NOT EXISTS last_claim_at timestamptz;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_ai_executor_api_protocol'
          AND conrelid = 'ai_executor_node'::regclass
    ) THEN
        ALTER TABLE ai_executor_node
            ADD CONSTRAINT ck_ai_executor_api_protocol
            CHECK (api_protocol IN ('LEGACY', 'REGENT'));
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_ai_executor_agent_class'
          AND conrelid = 'ai_executor_node'::regclass
    ) THEN
        ALTER TABLE ai_executor_node
            ADD CONSTRAINT ck_ai_executor_agent_class
            CHECK (agent_class IS NULL OR agent_class IN ('main', 'assistant', 'subagent', 'subtask'));
    END IF;
END $$;

COMMENT ON COLUMN ai_executor_node.api_protocol IS '节点协议方言：LEGACY（旧 ApiResponse 信封）/ REGENT（裸 JSON 线格式）';
COMMENT ON COLUMN ai_executor_node.agent_class IS '节点级分类覆盖：main/assistant/subagent/subtask；NULL=未覆盖（使用 capabilities 建议值）';
COMMENT ON COLUMN ai_executor_node.previous_token_hash IS '轮换前的旧 token SHA-256 哈希（宽限期内仍可鉴权）';
COMMENT ON COLUMN ai_executor_node.previous_token_expires_at IS '旧 token 宽限期截止时间';
COMMENT ON COLUMN ai_executor_node.last_claim_at IS '最近一次 claim 时间（节点级限流）';

CREATE INDEX IF NOT EXISTS idx_ai_executor_prev_token ON ai_executor_node (previous_token_hash)
    WHERE previous_token_hash IS NOT NULL;

-- 节点上报的 agent 注册表（aggregate 节点 agents[] 或 per-agent 节点顶层能力）
CREATE TABLE IF NOT EXISTS ai_executor_node_agent (
    id                      bigserial    PRIMARY KEY,
    node_id                 bigint       NOT NULL REFERENCES ai_executor_node (id) ON DELETE CASCADE,
    agent_id                varchar(64)  NOT NULL,
    model                   varchar(128),
    context_window          integer,
    thinking_levels         jsonb,
    default_thinking_level  varchar(16),
    agent_class             varchar(16),
    adapter                 varchar(64),
    transport               varchar(64),
    stages                  jsonb,
    max_concurrency         integer,
    version                 varchar(64),
    status                  varchar(16)  NOT NULL DEFAULT 'ACTIVE',
    last_seen_at            timestamptz,
    raw                     jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at              timestamptz  NOT NULL DEFAULT now(),
    updated_at              timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uk_ai_executor_node_agent UNIQUE (node_id, agent_id),
    CONSTRAINT ck_ai_executor_node_agent_status
        CHECK (status IN ('ACTIVE', 'STALE', 'OFFLINE'))
);

COMMENT ON TABLE ai_executor_node_agent IS '执行器节点上报的 agent 能力注册表（白名单解析后落库，不保存 bin/args/env/路径）';
COMMENT ON COLUMN ai_executor_node_agent.status IS 'ACTIVE=本次心跳上报；STALE=本次心跳缺失（不参与派发）';

-- 可复用接入码：记录 (接入码, 节点) 兑换归属，用于同码同名幂等 enroll 与计数
CREATE TABLE IF NOT EXISTS ai_executor_enroll_redemption (
    code_id     bigint       NOT NULL REFERENCES ai_executor_enroll_code (id) ON DELETE CASCADE,
    node_id     bigint       NOT NULL REFERENCES ai_executor_node (id) ON DELETE CASCADE,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uk_ai_executor_enroll_redemption UNIQUE (code_id, node_id)
);

COMMENT ON TABLE ai_executor_enroll_redemption IS '接入码兑换归属：一个接入码可绑定多个不同节点，used_count=已绑定不同节点数';

ALTER TABLE ai_executor_enroll_code ALTER COLUMN max_uses SET DEFAULT 64;

-- 已删除节点 token 墓碑：删除节点后仍能以 401 NODE_UNKNOWN 给出"节点已不存在"明确文案
CREATE TABLE IF NOT EXISTS ai_executor_deleted_token (
    token_hash  char(64)     PRIMARY KEY,
    node_name   varchar(64)  NOT NULL,
    deleted_at  timestamptz  NOT NULL DEFAULT now()
);

COMMENT ON TABLE ai_executor_deleted_token IS '已删除执行节点 token 墓碑（仅用于 401 NODE_UNKNOWN 的删除原因文案判定）';
