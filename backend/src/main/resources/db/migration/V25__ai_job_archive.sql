-- =============================================================================
-- SteadTrack 项目管理服务 —— AI 历史异常任务归档（任务池对账）
-- 文件: V25__ai_job_archive.sql
-- 目标库: PostgreSQL 16
-- 前置: V16__ai_automation.sql
--
-- 设计要点:
--   * ai_job_archive 只记录归档元数据，不修改 ai_job.status 与执行历史。
--   * 归档/已被同工作项同阶段更新任务取代的历史失败不计入任务池汇总与列表。
--   * 取消归档即删除归档记录，可完全恢复。
-- =============================================================================

CREATE TABLE ai_job_archive (
    job_id      bigint       PRIMARY KEY REFERENCES ai_job (id) ON DELETE CASCADE,
    reason      text,
    archived_by bigint       NOT NULL REFERENCES app_user (id),
    archived_at timestamptz  NOT NULL DEFAULT now()
);

COMMENT ON TABLE  ai_job_archive             IS 'AI 历史异常任务归档表：仅隐藏任务池展示，不改变任务状态';
COMMENT ON COLUMN ai_job_archive.job_id      IS '被归档的 AI 任务 ID';
COMMENT ON COLUMN ai_job_archive.reason      IS '归档原因（例如 MR 已合并、历史失败对账）';
COMMENT ON COLUMN ai_job_archive.archived_by IS '执行归档操作的用户 ID';
COMMENT ON COLUMN ai_job_archive.archived_at IS '归档时间';
