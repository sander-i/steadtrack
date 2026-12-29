-- =============================================================================
-- SteadTrack 项目管理服务 —— BUG 修复验收流程（STEADTRACK-20）
-- 文件: V12__bug_verification.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql、V8__notification.sql
--
-- 设计要点:
--   * 「待验证」不是新类别，而是 doing 类别状态上的布尔标记
--     workflow_state.verification。每个项目最多一个启用中的验收状态，
--     项目未配置时保持原有工作流（兼容存量项目）。
--   * 四眼原则（修复人不能自验）是项目级策略，默认开启；平台管理员仍可代验。
--   * 验证记录独立成表，只追加，不提供修改/删除接口；活动流同时写一条
--     work_item_event(field='verification')，满足「留痕可审计」。
--   * duration_seconds 在写入时按「进入待验证状态 → 提交结论」计算一次。
-- =============================================================================

-- =============================================================================
-- 1. 状态配置：验收状态标记
-- =============================================================================
ALTER TABLE workflow_state
    ADD COLUMN verification boolean NOT NULL DEFAULT false;

COMMENT ON COLUMN workflow_state.verification IS '是否为 BUG 验收状态（「待验证」）；仅 doing 类别可标记，每个项目最多一个启用中的验收状态';

ALTER TABLE workflow_state
    ADD CONSTRAINT ck_state_verification_doing CHECK (NOT verification OR category = 'doing');

-- 同一项目最多一个启用中的验收状态；停用中的历史验收状态不参与唯一约束。
CREATE UNIQUE INDEX uk_state_verification_active
    ON workflow_state (project_id)
    WHERE verification AND active;


-- =============================================================================
-- 2. 项目策略：四眼原则
-- =============================================================================
ALTER TABLE project
    ADD COLUMN bug_verification_four_eyes boolean NOT NULL DEFAULT true;

COMMENT ON COLUMN project.bug_verification_four_eyes IS 'BUG 验收四眼原则：true（默认）禁止修复人（负责人）自验；false 允许自验';


-- =============================================================================
-- 3. 验证记录（只追加）
-- =============================================================================
CREATE TABLE work_item_verification (
    id               bigserial    PRIMARY KEY,
    item_id          bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    project_id       bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    verifier_id      bigint       NOT NULL REFERENCES app_user (id),
    conclusion       varchar(8)   NOT NULL,
    environment      varchar(128),
    verified_version varchar(64),
    note             text,
    evidence_url     varchar(1000),
    state_id         bigint       NOT NULL,
    entered_at       timestamptz  NOT NULL,
    duration_seconds bigint       NOT NULL DEFAULT 0,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_wiv_conclusion CHECK (conclusion IN ('PASS', 'FAIL')),
    CONSTRAINT ck_wiv_duration   CHECK (duration_seconds >= 0),
    CONSTRAINT ck_wiv_entered    CHECK (entered_at <= created_at)
);

COMMENT ON TABLE  work_item_verification                  IS 'BUG 修复验收记录（STEADTRACK-20）；只追加，普通编辑接口不可修改';
COMMENT ON COLUMN work_item_verification.id               IS '主键';
COMMENT ON COLUMN work_item_verification.item_id          IS '工作项 ID（仅 BUG），删除工作项时级联删除';
COMMENT ON COLUMN work_item_verification.project_id       IS '项目 ID，统计与权限过滤用';
COMMENT ON COLUMN work_item_verification.verifier_id      IS '验证人用户 ID';
COMMENT ON COLUMN work_item_verification.conclusion       IS '结论：PASS 通过 / FAIL 不通过（打回）';
COMMENT ON COLUMN work_item_verification.environment      IS '验证环境，如 staging、生产预发';
COMMENT ON COLUMN work_item_verification.verified_version IS '验证版本 / 构建号';
COMMENT ON COLUMN work_item_verification.note             IS '验证备注；打回时记录原因';
COMMENT ON COLUMN work_item_verification.evidence_url     IS '证据链接（附件能力落地前先收集外部链接）';
COMMENT ON COLUMN work_item_verification.state_id         IS '提交结论时所处的验收状态 ID';
COMMENT ON COLUMN work_item_verification.entered_at       IS '进入该验收状态的时间（取自最近 state_id 事件）';
COMMENT ON COLUMN work_item_verification.duration_seconds IS '验收时长（秒）= created_at - entered_at，写入时求值';
COMMENT ON COLUMN work_item_verification.created_at       IS '提交时间';

CREATE INDEX idx_wiv_item_time    ON work_item_verification (item_id, created_at DESC, id DESC);
CREATE INDEX idx_wiv_project_time ON work_item_verification (project_id, created_at);
CREATE INDEX idx_wiv_project_conc ON work_item_verification (project_id, conclusion);


-- =============================================================================
-- 4. 站内通知：新增 VERIFICATION 类型
-- =============================================================================
ALTER TABLE notification DROP CONSTRAINT ck_notification_type;

ALTER TABLE notification
    ADD CONSTRAINT ck_notification_type CHECK (type IN (
        'ASSIGNED', 'STATE_CHANGED', 'COMMENTED', 'MENTIONED', 'RESTORED', 'VERIFICATION'
    ));

COMMENT ON COLUMN notification.type IS '类型：ASSIGNED/STATE_CHANGED/COMMENTED/MENTIONED/RESTORED/VERIFICATION；MENTIONED 与 COMMENTED 互斥';
