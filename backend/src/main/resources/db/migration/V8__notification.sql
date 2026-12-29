-- =============================================================================
-- SteadTrack 项目管理服务 —— 站内通知
-- 文件: V8__notification.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 对齐上游: docs/2026-12-07-SteadTrack-M3-通知与@提醒设计.md §3
--
-- 版本号说明（重要）:
--   * V7 保留给「事件分区预案」（架构设计 §8.5），本轮**跳过 V7 直接用 V8**。
--   * Flyway 按版本号升序应用，不要求相邻；validate 的 ignoreMissingMigrations
--     只针对「已应用但文件被删除」，与新增版本号跳过中间号无关。
--   * 若将来真的实施 V7__event_partition.sql，届时库中已应用 V8，V7 属乱序迁移，
--     需 spring.flyway.out-of-order=true 或改号为 V9，届时单独评审。
--
-- 设计要点:
--   * 通知不是业务数据：不存 deleted_at，用户删除 = 物理删除；过期由清理任务删除。
--   * title/body 为生成时快照，不随后续工作项变更而变化（避免点进去内容不一致）。
--   * item_key/actor_name 冗余，避免列表页 N+1。
--   * dedupe_key + 部分唯一索引保证「同一次操作重复触发只留一条」，且 NULL 不参与唯一。
-- =============================================================================


-- =============================================================================
-- 1. 通知表
-- =============================================================================
CREATE TABLE notification (
    id          bigserial     PRIMARY KEY,
    user_id     bigint        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    type        varchar(24)   NOT NULL,
    project_id  bigint        REFERENCES project (id) ON DELETE CASCADE,
    item_id     bigint,
    item_key    varchar(24),
    comment_id  bigint,
    actor_id    bigint,
    actor_name  varchar(64),
    title       varchar(256)  NOT NULL,
    body        varchar(512),
    link        varchar(512)  NOT NULL,
    dedupe_key  varchar(128),
    read_at     timestamptz,
    created_at  timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT ck_notification_type CHECK (type IN (
        'ASSIGNED', 'STATE_CHANGED', 'COMMENTED', 'MENTIONED', 'RESTORED'
    )),
    CONSTRAINT ck_notification_title CHECK (length(btrim(title)) > 0)
);

COMMENT ON TABLE  notification            IS '站内通知表（M3 N-01）；按用户隔离，物理删除，过期由清理任务回收';
COMMENT ON COLUMN notification.id         IS '主键，bigserial 自增';
COMMENT ON COLUMN notification.user_id    IS '收件人；通知按用户隔离，项目权限在生成时已校验';
COMMENT ON COLUMN notification.type       IS '类型：ASSIGNED/STATE_CHANGED/COMMENTED/MENTIONED/RESTORED；MENTIONED 与 COMMENTED 互斥';
COMMENT ON COLUMN notification.project_id IS '所属项目；项目删除时级联清理';
COMMENT ON COLUMN notification.item_id    IS '工作项 ID；无物理外键（通知为快照，工作项删除后仍可保留）';
COMMENT ON COLUMN notification.item_key   IS '工作项编号冗余，避免列表页 N+1';
COMMENT ON COLUMN notification.comment_id IS '评论类通知可跳转到具体评论锚点';
COMMENT ON COLUMN notification.actor_id   IS '操作人 ID，供前端渲染头像';
COMMENT ON COLUMN notification.actor_name IS '操作人昵称快照，避免列表页查用户';
COMMENT ON COLUMN notification.title      IS '标题快照，生成时不随后续变更';
COMMENT ON COLUMN notification.body       IS '正文快照（评论摘要等），生成时不随后续变更';
COMMENT ON COLUMN notification.link       IS '前端跳转路径，如 /projects/PAY/items/PAY-12#comment-88';
COMMENT ON COLUMN notification.dedupe_key IS '幂等去重键；同一次操作重复触发时只留一条，NULL 不参与唯一';
COMMENT ON COLUMN notification.read_at    IS '已读时间；NULL 表示未读';
COMMENT ON COLUMN notification.created_at IS '创建时间';


-- =============================================================================
-- 2. 索引
-- =============================================================================

-- 幂等去重：同一收件人同一 dedupe_key 只允许一条；dedupe_key 为空的行不参与。
CREATE UNIQUE INDEX uk_notification_dedupe
    ON notification (user_id, dedupe_key)
    WHERE dedupe_key IS NOT NULL;

-- 未读数：部分索引只覆盖未读行，铃铛轮询走这里（设计 §5.4）。
CREATE INDEX idx_notification_user_unread
    ON notification (user_id, created_at DESC)
    WHERE read_at IS NULL;

-- 列表分页：按用户 + 时间倒序，id 作为稳定次序第二键。
CREATE INDEX idx_notification_user_created
    ON notification (user_id, created_at DESC, id DESC);

-- 清理任务：按 created_at 扫描过期未读。
CREATE INDEX idx_notification_created
    ON notification (created_at);
