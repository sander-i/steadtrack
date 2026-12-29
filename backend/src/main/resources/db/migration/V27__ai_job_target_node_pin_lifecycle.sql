-- 长期并发调度方案：为 ai_job.target_node_name 增加硬绑定元数据与生命周期字段（expand-only）。
-- 1) 新增可空列，兼容旧版本后端滚动期读写；
-- 2) 为 QUEUED 绑定清理/过期扫描创建部分索引；
-- 3) 将存量非空 target_node_name 标记为 LEGACY_IMPLICIT 并设 expires_at=now()，
--    交由应用启动/定时 reconciler 原子释放并记录 TARGET_NODE_RELEASED 审计事件。

ALTER TABLE ai_job
    ADD COLUMN IF NOT EXISTS target_node_pin_source varchar(32),
    ADD COLUMN IF NOT EXISTS target_node_pin_by bigint,
    ADD COLUMN IF NOT EXISTS target_node_pin_at timestamp with time zone,
    ADD COLUMN IF NOT EXISTS target_node_pin_expires_at timestamp with time zone,
    ADD COLUMN IF NOT EXISTS target_node_pin_reason varchar(500);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_ai_job_target_node_pin_source'
          AND conrelid = 'ai_job'::regclass
    ) THEN
        ALTER TABLE ai_job
            ADD CONSTRAINT ck_ai_job_target_node_pin_source
            CHECK (target_node_pin_source IS NULL OR target_node_pin_source IN (
                'MANUAL_START',
                'MANUAL_ASSIGN',
                'MANUAL_TRANSFER',
                'LEGACY_IMPLICIT'
            ));
    END IF;
END $$;

COMMENT ON COLUMN ai_job.target_node_pin_source IS '节点硬绑定来源：MANUAL_START/MANUAL_ASSIGN/MANUAL_TRANSFER/LEGACY_IMPLICIT；为空表示无显式绑定';
COMMENT ON COLUMN ai_job.target_node_pin_by IS '创建人工节点绑定的用户 ID';
COMMENT ON COLUMN ai_job.target_node_pin_at IS '节点绑定创建时间';
COMMENT ON COLUMN ai_job.target_node_pin_expires_at IS '节点绑定过期时间；到期后由 reconciler 自动释放';
COMMENT ON COLUMN ai_job.target_node_pin_reason IS '节点绑定原因或迁移说明';

CREATE INDEX IF NOT EXISTS idx_ai_job_queued_pin_expires
    ON ai_job (target_node_pin_expires_at, id)
    WHERE status = 'QUEUED' AND target_node_name IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_ai_job_queued_pin_source
    ON ai_job (target_node_pin_source, target_node_name, id)
    WHERE status = 'QUEUED' AND target_node_name IS NOT NULL;

-- 存量非空绑定统一标记为 LEGACY_IMPLICIT，待 reconciler 立即自愈并记录审计事件。
UPDATE ai_job
SET target_node_pin_source = 'LEGACY_IMPLICIT',
    target_node_pin_at = COALESCE(target_node_pin_at, updated_at, now()),
    target_node_pin_expires_at = COALESCE(target_node_pin_expires_at, now()),
    target_node_pin_reason = COALESCE(target_node_pin_reason, '存量历史隐式节点绑定，待自动释放')
WHERE target_node_name IS NOT NULL
  AND target_node_pin_source IS NULL;
