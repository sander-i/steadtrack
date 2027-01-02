-- =============================================================================
-- SteadTrack 项目管理服务 —— 迭代、里程碑、工时
-- 文件: V9__iteration_milestone_worklog.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql（project / work_item / app_user）
--
-- 对齐上游: docs/2026-12-07-SteadTrack-M3-迭代里程碑与工时设计.md §3
--
-- 版本号说明:
--   * V7 保留给「事件分区预案」（架构设计 §8.5），V8 已用于站内通知，本轮用 V9。
--   * 三张表一次性建好；工时（worklog）的读写由 M3-2 第二批实现，
--     本批只保证表结构与索引就位，避免第二批再排一个迁移号。
--
-- 设计要点:
--   * iteration / milestone 以 project_id 为作用域，与 workflow_state 同构：
--     没有 version，也没有 deleted_at（配置类数据用物理删除 + 引用保护）。
--   * 名称项目内唯一：uk_iteration_project_name / uk_milestone_project_name。
--   * 一个项目最多一个 ACTIVE 迭代：部分唯一索引 uk_iteration_one_active 兜底并发。
--   * 被工作项引用时禁止删除由应用层判断（3016）；work_item 上的
--     ON DELETE SET NULL 只是兜底，保证外键不会阻塞删除。
--   * 工时是明细记录，无软删除；hours 用 CHECK 收紧到 0 < x <= 24。
-- =============================================================================


-- =============================================================================
-- 1. 迭代表
-- =============================================================================
CREATE TABLE iteration (
    id          bigserial    PRIMARY KEY,
    project_id  bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    name        varchar(64)  NOT NULL,
    goal        varchar(512),
    status      varchar(16)  NOT NULL DEFAULT 'PLANNED',
    start_date  date,
    end_date    date,
    sort        int          NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_iteration_status CHECK (status IN ('PLANNED', 'ACTIVE', 'COMPLETED')),
    CONSTRAINT ck_iteration_name   CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_iteration_dates  CHECK (end_date IS NULL OR start_date IS NULL OR end_date >= start_date)
);

COMMENT ON TABLE  iteration             IS '迭代表（M3-2 I-01）；项目内的开发周期，手动切换状态';
COMMENT ON COLUMN iteration.id          IS '主键，bigserial 自增';
COMMENT ON COLUMN iteration.project_id  IS '所属项目；项目删除时级联清理';
COMMENT ON COLUMN iteration.name        IS '迭代名称，项目内唯一，1–64 字符';
COMMENT ON COLUMN iteration.goal        IS '迭代目标，可空，≤512 字符';
COMMENT ON COLUMN iteration.status      IS '状态：PLANNED / ACTIVE / COMPLETED；一个项目最多一个 ACTIVE';
COMMENT ON COLUMN iteration.start_date  IS '开始日期，可空';
COMMENT ON COLUMN iteration.end_date    IS '结束日期，可空；与开始日期同时存在时必须不早于开始日期';
COMMENT ON COLUMN iteration.sort        IS '手工排序，升序；同值按 id 升序';
COMMENT ON COLUMN iteration.created_at  IS '创建时间';
COMMENT ON COLUMN iteration.updated_at  IS '更新时间';

-- 名称项目内唯一（设计 §4.4：重复返回 409 + 3014）
CREATE UNIQUE INDEX uk_iteration_project_name ON iteration (project_id, name);
-- 列表排序：按 sort、id
CREATE INDEX idx_iteration_project_sort ON iteration (project_id, sort, id);
-- 一个项目最多一个 ACTIVE 迭代；并发切换时由该索引兜底 → 409 + 3015
CREATE UNIQUE INDEX uk_iteration_one_active ON iteration (project_id) WHERE status = 'ACTIVE';


-- =============================================================================
-- 2. 里程碑表
-- =============================================================================
CREATE TABLE milestone (
    id          bigserial    PRIMARY KEY,
    project_id  bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    name        varchar(64)  NOT NULL,
    description varchar(512),
    due_date    date,
    reached     boolean      NOT NULL DEFAULT false,
    reached_at  timestamptz,
    sort        int          NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_milestone_name CHECK (length(btrim(name)) BETWEEN 1 AND 64),
    CONSTRAINT ck_milestone_reached CHECK ((reached AND reached_at IS NOT NULL)
                                        OR (NOT reached AND reached_at IS NULL))
);

COMMENT ON TABLE  milestone              IS '里程碑表（M3-2 I-02）；项目内的时间点目标，无状态枚举，只有是否达成';
COMMENT ON COLUMN milestone.id           IS '主键，bigserial 自增';
COMMENT ON COLUMN milestone.project_id   IS '所属项目；项目删除时级联清理';
COMMENT ON COLUMN milestone.name         IS '里程碑名称，项目内唯一，1–64 字符';
COMMENT ON COLUMN milestone.description  IS '描述，可空，≤512 字符';
COMMENT ON COLUMN milestone.due_date     IS '目标日期，可空';
COMMENT ON COLUMN milestone.reached      IS '是否已达成，由用户手动勾选';
COMMENT ON COLUMN milestone.reached_at   IS '达成时间；reached=true 时非空，false 时必须为空（ck_milestone_reached 强制）';
COMMENT ON COLUMN milestone.sort         IS '手工排序，升序；同值按 id 升序';
COMMENT ON COLUMN milestone.created_at   IS '创建时间';
COMMENT ON COLUMN milestone.updated_at   IS '更新时间';

-- 名称项目内唯一（与迭代各自表内唯一，允许跨表同名，设计 §8 R-06）
CREATE UNIQUE INDEX uk_milestone_project_name ON milestone (project_id, name);
-- 列表排序：按 sort、id
CREATE INDEX idx_milestone_project_sort ON milestone (project_id, sort, id);
-- 按目标日期检索（甘特/日历类视图预留）
CREATE INDEX idx_milestone_due ON milestone (project_id, due_date);


-- =============================================================================
-- 3. 工时表（M3-2 第二批使用，本批只建表）
-- =============================================================================
CREATE TABLE worklog (
    id          bigserial    PRIMARY KEY,
    item_id     bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    user_id     bigint       NOT NULL REFERENCES app_user (id),
    work_date   date         NOT NULL,
    hours       numeric(5,2) NOT NULL,
    note        varchar(512),
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_worklog_hours CHECK (hours > 0 AND hours <= 24),
    CONSTRAINT ck_worklog_note  CHECK (note IS NULL OR length(note) <= 512)
);

COMMENT ON TABLE  worklog             IS '工时登记表（M3-2 W-01）；明细记录，物理删除，无软删除';
COMMENT ON COLUMN worklog.id          IS '主键，bigserial 自增';
COMMENT ON COLUMN worklog.item_id     IS '所属工作项；工作项物理删除时级联清理（工作项通常只软删，工时保留）';
COMMENT ON COLUMN worklog.user_id     IS '登记人';
COMMENT ON COLUMN worklog.work_date   IS '工时日期，不能晚于今天（应用层校验）';
COMMENT ON COLUMN worklog.hours       IS '小时数，0 < x <= 24；单条不应超过一天';
COMMENT ON COLUMN worklog.note        IS '备注，可空，≤512 字符';
COMMENT ON COLUMN worklog.created_at  IS '创建时间';
COMMENT ON COLUMN worklog.updated_at  IS '更新时间';

-- 工作项详情页：按工作项 + 日期倒序
CREATE INDEX idx_worklog_item_date ON worklog (item_id, work_date DESC, id DESC);
-- 按人检索（本轮不做汇总报表，索引留给后续）
CREATE INDEX idx_worklog_user_date ON worklog (user_id, work_date DESC);


-- =============================================================================
-- 4. work_item 增加迭代/里程碑归属
-- =============================================================================
ALTER TABLE work_item
    ADD COLUMN iteration_id bigint REFERENCES iteration (id) ON DELETE SET NULL,
    ADD COLUMN milestone_id bigint REFERENCES milestone (id) ON DELETE SET NULL;

COMMENT ON COLUMN work_item.iteration_id IS '所属迭代，可空（M3-2 I-03）；删除迭代时置空，业务上被引用时禁止删除';
COMMENT ON COLUMN work_item.milestone_id IS '关联里程碑，可空（M3-2 I-03）；与迭代相互独立';

-- 按迭代筛选：部分索引只覆盖未删除且已归属的行
CREATE INDEX idx_wi_iteration ON work_item (project_id, iteration_id, updated_at DESC)
    WHERE deleted_at IS NULL AND iteration_id IS NOT NULL;
-- 按里程碑筛选
CREATE INDEX idx_wi_milestone ON work_item (project_id, milestone_id, updated_at DESC)
    WHERE deleted_at IS NULL AND milestone_id IS NOT NULL;


-- =============================================================================
-- 5. 通用触发器：维护 updated_at（与 V1 §6 一致）
-- =============================================================================
CREATE TRIGGER tg_iteration_updated_at BEFORE UPDATE ON iteration FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_milestone_updated_at BEFORE UPDATE ON milestone FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_worklog_updated_at   BEFORE UPDATE ON worklog   FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
