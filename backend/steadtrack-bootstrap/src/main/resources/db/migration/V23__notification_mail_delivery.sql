-- =============================================================================
-- SteadTrack 项目管理服务 —— 邮件通知投递队列与状态记录（STEADTRACK-1）
-- 文件: V23__notification_mail_delivery.sql
-- 目标库: PostgreSQL 16
-- 前置: V8__notification.sql
--
-- 设计要点:
--   * 记录每一封通知邮件的投递状态（PENDING / SENDING / SENT / FAILED）、
--     重试次数、下次重试时间与最后失败原因，便于追踪与指数退避重试。
--   * 幂等去重：uk_nmd_user_dedupe 与站内通知 dedupe_key 配合，避免重复建单。
--   * 频率控制：uk_nmd_pending_coalesce 保证同一收件人、同一工作项在合并窗口内
--     （status = 'PENDING' AND attempt_count = 0）只保留一条待发记录，后续事件
--     追加到 payload_events JSONB 数组并在窗口到期后合并为一封邮件发送。
-- =============================================================================

CREATE TABLE notification_mail_delivery (
    id                bigserial    PRIMARY KEY,
    user_id           bigint       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    recipient_email   varchar(255) NOT NULL,
    notification_type varchar(24)  NOT NULL,
    project_id        bigint       REFERENCES project (id) ON DELETE CASCADE,
    item_id           bigint,
    item_key          varchar(24),
    dedupe_key        varchar(128) NOT NULL,
    coalesce_key      varchar(128) NOT NULL,
    subject           varchar(256) NOT NULL,
    payload_events    jsonb        NOT NULL DEFAULT '[]'::jsonb,
    merged_count      int          NOT NULL DEFAULT 1,
    status            varchar(16)  NOT NULL DEFAULT 'PENDING',
    attempt_count     int          NOT NULL DEFAULT 0,
    max_attempts      int          NOT NULL DEFAULT 3,
    next_attempt_at   timestamptz  NOT NULL DEFAULT now(),
    last_error        varchar(512),
    sent_at           timestamptz,
    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_nmd_status        CHECK (status IN ('PENDING', 'SENDING', 'SENT', 'FAILED')),
    CONSTRAINT ck_nmd_merged_count  CHECK (merged_count >= 1),
    CONSTRAINT ck_nmd_attempt_count CHECK (attempt_count >= 0),
    CONSTRAINT ck_nmd_max_attempts  CHECK (max_attempts >= 1)
);

COMMENT ON TABLE  notification_mail_delivery                   IS '邮件通知投递记录与重试队列（STEADTRACK-1）';
COMMENT ON COLUMN notification_mail_delivery.id                IS '主键';
COMMENT ON COLUMN notification_mail_delivery.user_id           IS '收件用户 ID';
COMMENT ON COLUMN notification_mail_delivery.recipient_email   IS '投递目标邮箱（用户邮箱或默认收件人）';
COMMENT ON COLUMN notification_mail_delivery.notification_type IS '首条通知类型（合并时代表首个事件类型）';
COMMENT ON COLUMN notification_mail_delivery.project_id        IS '所属项目 ID';
COMMENT ON COLUMN notification_mail_delivery.item_id           IS '工作项 ID；批量汇总通知可为空';
COMMENT ON COLUMN notification_mail_delivery.item_key          IS '工作项编号冗余';
COMMENT ON COLUMN notification_mail_delivery.dedupe_key        IS '首条通知的幂等去重键';
COMMENT ON COLUMN notification_mail_delivery.coalesce_key      IS '频率控制合并键（同工作项为 item:{itemId}，其余为 dedupe:{dedupeKey}）';
COMMENT ON COLUMN notification_mail_delivery.subject           IS '当前邮件主题（合并后会更新为汇总主题）';
COMMENT ON COLUMN notification_mail_delivery.payload_events    IS '合并的事件快照 JSONB 数组（按时间升序）';
COMMENT ON COLUMN notification_mail_delivery.merged_count      IS '合并的事件条数（>= 1）';
COMMENT ON COLUMN notification_mail_delivery.status            IS '投递状态：PENDING / SENDING / SENT / FAILED';
COMMENT ON COLUMN notification_mail_delivery.attempt_count     IS '已尝试发送次数';
COMMENT ON COLUMN notification_mail_delivery.max_attempts      IS '最大允许尝试次数（含首次）';
COMMENT ON COLUMN notification_mail_delivery.next_attempt_at   IS '下次允许投递或重试时间';
COMMENT ON COLUMN notification_mail_delivery.last_error        IS '最近一次失败原因摘要（已截断，不含敏感凭据）';
COMMENT ON COLUMN notification_mail_delivery.sent_at           IS '发送成功时间';
COMMENT ON COLUMN notification_mail_delivery.created_at        IS '创建时间';
COMMENT ON COLUMN notification_mail_delivery.updated_at        IS '最近更新时间';

-- 幂等：同一用户同一 dedupe_key 只建一次首条投递任务。
CREATE UNIQUE INDEX uk_nmd_user_dedupe
    ON notification_mail_delivery (user_id, dedupe_key);

-- 频率控制：同一用户同一 coalesce_key 在合并窗口内（尚未尝试发送）仅留一条待发记录。
CREATE UNIQUE INDEX uk_nmd_pending_coalesce
    ON notification_mail_delivery (user_id, coalesce_key)
    WHERE status = 'PENDING' AND attempt_count = 0;

-- 定时扫描到期 PENDING 记录。
CREATE INDEX idx_nmd_pending_next_attempt
    ON notification_mail_delivery (next_attempt_at, id)
    WHERE status = 'PENDING';

-- 超时 SENDING 回收与历史记录清理。
CREATE INDEX idx_nmd_status_updated
    ON notification_mail_delivery (status, updated_at);
