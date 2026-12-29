-- =============================================================================
-- SteadTrack 项目管理服务 —— Bug 专属字段
-- 文件: V4__bug_fields.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 依据: docs/2026-12-06-SteadTrack-评审决策记录.md D-08
--   「影响范围」「修复版本」纳入 v1，仅 BUG 类型可填。
--
-- 说明:
--   * 两列均可空；非 BUG 类型必须为 NULL（ck_item_bug_fields 强制）。
--   * severity 仍为 BUG 必填，本文件不改。
--   * 用 ADD COLUMN（不带 DEFAULT）不会重写表，5000 行量级瞬时完成。
-- =============================================================================

ALTER TABLE work_item
    ADD COLUMN affected_scope varchar(128),
    ADD COLUMN fix_version    varchar(32);

COMMENT ON COLUMN work_item.affected_scope IS '影响范围，仅 BUG 可填（FR-ITEM-04 扩展）；非 BUG 必须为 NULL';
COMMENT ON COLUMN work_item.fix_version    IS '修复版本，仅 BUG 可填（FR-ITEM-04 扩展）；非 BUG 必须为 NULL';

ALTER TABLE work_item
    ADD CONSTRAINT ck_item_bug_fields CHECK (
        type = 'BUG'
     OR (affected_scope IS NULL AND fix_version IS NULL)
    );

-- 按修复版本检索（发版前筛出「本版本要修的 Bug」）
CREATE INDEX idx_wi_fix_version
    ON work_item (project_id, fix_version)
    WHERE deleted_at IS NULL AND fix_version IS NOT NULL;

-- 按影响范围检索
CREATE INDEX idx_wi_affected_scope
    ON work_item (project_id, affected_scope)
    WHERE deleted_at IS NULL AND affected_scope IS NOT NULL;
