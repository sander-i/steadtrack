-- =============================================================================
-- SteadTrack 项目管理服务 —— AI 异常任务与 BUG 修复单关联（STEADTRACK-73）
-- 文件: V24__ai_job_bug_link.sql
-- 目标库: PostgreSQL 16
-- 前置: V16__ai_automation.sql
--
-- 设计要点:
--   * ai_job_bug_link 维护 ai_job 与 BUG 工作项的多对多关联与归一化错误指纹，
--     避免污染 ai_job.payload / result JSON 结构。
--   * ai_job_bug_submission 记录 create-bug 的 Idempotency-Key 幂等映射，
--     保证相同 Idempotency-Key 重试时不会重复创建 BUG 工作项。
-- =============================================================================

CREATE TABLE ai_job_bug_link (
    id                bigserial    PRIMARY KEY,
    job_id            bigint       NOT NULL REFERENCES ai_job (id) ON DELETE CASCADE,
    bug_item_id       bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    error_fingerprint varchar(64)  NOT NULL,
    created_by        bigint       NOT NULL REFERENCES app_user (id),
    created_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uk_ai_job_bug_link UNIQUE (job_id, bug_item_id)
);

COMMENT ON TABLE  ai_job_bug_link                   IS 'AI 异常任务与 BUG 修复单关联表（STEADTRACK-73）';
COMMENT ON COLUMN ai_job_bug_link.id                IS '主键';
COMMENT ON COLUMN ai_job_bug_link.job_id            IS '关联的 AI 任务 ID';
COMMENT ON COLUMN ai_job_bug_link.bug_item_id       IS '关联的 BUG 工作项 ID';
COMMENT ON COLUMN ai_job_bug_link.error_fingerprint IS '归并聚类时的确定性归一化错误指纹（SHA-256 前 16 位）';
COMMENT ON COLUMN ai_job_bug_link.created_by        IS '建立关联的操作人 ID';
COMMENT ON COLUMN ai_job_bug_link.created_at        IS '关联创建时间';

CREATE INDEX idx_ai_job_bug_link_bug_item
    ON ai_job_bug_link (bug_item_id);

CREATE INDEX idx_ai_job_bug_link_fingerprint
    ON ai_job_bug_link (error_fingerprint);

CREATE TABLE ai_job_bug_submission (
    idempotency_key   varchar(128) PRIMARY KEY,
    project_id        bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    source_job_id     bigint       NOT NULL REFERENCES ai_job (id) ON DELETE CASCADE,
    bug_item_id       bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    error_fingerprint varchar(64)  NOT NULL,
    created_by        bigint       NOT NULL REFERENCES app_user (id),
    created_at        timestamptz  NOT NULL DEFAULT now()
);

COMMENT ON TABLE  ai_job_bug_submission                   IS 'AI 异常任务一键创建 BUG 的幂等提交记录（STEADTRACK-73）';
COMMENT ON COLUMN ai_job_bug_submission.idempotency_key   IS '调用方幂等键，全局唯一';
COMMENT ON COLUMN ai_job_bug_submission.project_id        IS '所属项目 ID';
COMMENT ON COLUMN ai_job_bug_submission.source_job_id     IS '发起提单的源 AI 任务 ID';
COMMENT ON COLUMN ai_job_bug_submission.bug_item_id       IS '首次创建的 BUG 工作项 ID';
COMMENT ON COLUMN ai_job_bug_submission.error_fingerprint IS '提单时的归一化错误指纹';
COMMENT ON COLUMN ai_job_bug_submission.created_by        IS '操作人 ID';
COMMENT ON COLUMN ai_job_bug_submission.created_at        IS '提交时间';

CREATE INDEX idx_ai_job_bug_submission_bug_item
    ON ai_job_bug_submission (bug_item_id);
