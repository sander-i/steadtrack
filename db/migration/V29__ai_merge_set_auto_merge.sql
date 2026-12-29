-- 合并集自动推进意图（STEADTRACK-99）：一旦用户在合并集审批或手动合并，持久化 auto_merge=true，
-- 后续基线同步/验证/刷新集自动续接审批并自动执行合并。
ALTER TABLE ai_merge_set ADD COLUMN IF NOT EXISTS auto_merge BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN ai_merge_set.auto_merge IS '是否已授权自动推进到合并（审批/手动合并后置 true，retry 清除）';
