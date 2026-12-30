-- STEADTRACK-40：REMOTE_AGENT 执行器随机接入码（支持 Agent 工具凭接入接口 + 接入码自助接入）。

CREATE TABLE ai_executor_enroll_code (
    id bigserial PRIMARY KEY,
    code_hash char(64) NOT NULL UNIQUE,
    code_prefix varchar(24) NOT NULL,
    default_node_name varchar(64),
    status varchar(16) NOT NULL DEFAULT 'ACTIVE',
    max_uses int NOT NULL DEFAULT 1,
    used_count int NOT NULL DEFAULT 0,
    expires_at timestamptz NOT NULL,
    created_by bigint REFERENCES app_user (id),
    used_by_node_id bigint REFERENCES ai_executor_node (id) ON DELETE SET NULL,
    used_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_enroll_status
        CHECK (status IN ('ACTIVE', 'USED', 'REVOKED', 'EXPIRED')),
    CONSTRAINT ck_ai_enroll_uses
        CHECK (max_uses >= 1 AND used_count >= 0 AND used_count <= max_uses)
);

COMMENT ON TABLE ai_executor_enroll_code IS '执行器节点自助接入码：仅存 SHA-256 哈希，用于一次性/限次换取长期节点 Token';
COMMENT ON COLUMN ai_executor_enroll_code.code_hash IS '接入码明文的 SHA-256 十六进制哈希（永不落库明文）';
COMMENT ON COLUMN ai_executor_enroll_code.code_prefix IS '脱敏前缀（如 STEADTRACK-A1B2...），用于列表展示识别';
COMMENT ON COLUMN ai_executor_enroll_code.default_node_name IS '可选预设节点名；为空时由 Agent 接入请求或主机名决定';
COMMENT ON COLUMN ai_executor_enroll_code.status IS 'ACTIVE / USED / REVOKED / EXPIRED';
COMMENT ON COLUMN ai_executor_enroll_code.max_uses IS '允许兑换最大次数（默认 1，一次性使用）';
COMMENT ON COLUMN ai_executor_enroll_code.used_count IS '已兑换次数';
COMMENT ON COLUMN ai_executor_enroll_code.expires_at IS '接入码过期时间';
COMMENT ON COLUMN ai_executor_enroll_code.created_by IS '生成该接入码的系统管理员';
COMMENT ON COLUMN ai_executor_enroll_code.used_by_node_id IS '最近一次使用该接入码创建的执行器节点';
COMMENT ON COLUMN ai_executor_enroll_code.used_at IS '最近一次兑换时间';

CREATE INDEX idx_ai_enroll_status_expires ON ai_executor_enroll_code (status, expires_at);
CREATE INDEX idx_ai_enroll_created_at ON ai_executor_enroll_code (created_at DESC);
