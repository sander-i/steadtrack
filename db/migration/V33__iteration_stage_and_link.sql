-- =============================================================================
-- SteadTrack 项目管理服务 —— 迭代阶段、基线分支与工作项关联
-- 文件: V33__iteration_stage_and_link.sql
-- 目标库: PostgreSQL 16
-- 前置: V32__integration_core.sql
--
-- 设计要点:
--   * iteration 增加基线分支与基线提交快照，均为可空；无仓库绑定的项目可留空。
--   * iteration.status 由 PLANNED/ACTIVE/COMPLETED 迁移为七阶段状态，
--     旧值 PLANNED/ACTIVE 映射为 DEV，COMPLETED 映射为 RELEASED。
--   * 去掉 uk_iteration_one_active，允许项目同时存在多个迭代。
--   * 新增 iteration_work_item 关联表，支撑一个需求拆到多个迭代；
--     回填现有 work_item.iteration_id 到关联表，work_item.iteration_id 标记废弃。
--   * 新增 project_iteration_stage_setting 项目级阶段开关，现有项目默认七阶段全启用。
-- =============================================================================


-- =============================================================================
-- 1. iteration 增加基线分支字段与七阶段状态
-- =============================================================================
ALTER TABLE iteration
    ADD COLUMN base_branch varchar(255),
    ADD COLUMN base_sha    varchar(40);

COMMENT ON COLUMN iteration.base_branch IS '迭代基线分支，可空；项目配置仓库时必填';
COMMENT ON COLUMN iteration.base_sha    IS '创建/更新迭代时基线分支 HEAD 快照（40 位 SHA），可空';

ALTER TABLE iteration DROP CONSTRAINT ck_iteration_status;

UPDATE iteration
   SET status = CASE status
                    WHEN 'PLANNED'   THEN 'DEV'
                    WHEN 'ACTIVE'    THEN 'DEV'
                    WHEN 'COMPLETED' THEN 'RELEASED'
                    ELSE status
                END;

ALTER TABLE iteration ALTER COLUMN status SET DEFAULT 'DEV';

ALTER TABLE iteration
    ADD CONSTRAINT ck_iteration_status CHECK (
        status IN ('DEV', 'SELF_TEST', 'INTEGRATION_TEST', 'PRODUCT_ACCEPTANCE',
                   'PRE_RELEASE_VERIFY', 'GRAY', 'RELEASED')
    );

COMMENT ON COLUMN iteration.status IS '迭代阶段：DEV / SELF_TEST / INTEGRATION_TEST / PRODUCT_ACCEPTANCE / PRE_RELEASE_VERIFY / GRAY / RELEASED';

DROP INDEX IF EXISTS uk_iteration_one_active;


-- =============================================================================
-- 2. 迭代与工作项关联表
-- =============================================================================
CREATE TABLE iteration_work_item (
    id           bigserial    PRIMARY KEY,
    project_id   bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    iteration_id bigint       NOT NULL REFERENCES iteration (id) ON DELETE CASCADE,
    work_item_id bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    mounted_by   bigint       REFERENCES app_user (id) ON DELETE SET NULL,
    mounted_at   timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uk_iteration_work_item UNIQUE (iteration_id, work_item_id)
);

COMMENT ON TABLE  iteration_work_item             IS '迭代与工作项关联（一个需求可拆到多个迭代，不同子项挂不同迭代）';
COMMENT ON COLUMN iteration_work_item.project_id   IS '所属项目，冗余用于越权校验与按项目查询';
COMMENT ON COLUMN iteration_work_item.iteration_id IS '迭代 ID';
COMMENT ON COLUMN iteration_work_item.work_item_id IS '工作项 ID（需求本身或其任务/子需求）';
COMMENT ON COLUMN iteration_work_item.mounted_by   IS '挂载人用户 ID，可空（回填数据为 NULL）';
COMMENT ON COLUMN iteration_work_item.mounted_at   IS '挂载时间';

CREATE INDEX idx_iwi_iteration ON iteration_work_item (iteration_id);
CREATE INDEX idx_iwi_work_item ON iteration_work_item (work_item_id);
CREATE INDEX idx_iwi_project ON iteration_work_item (project_id);

-- 回填现有 work_item.iteration_id 归属
INSERT INTO iteration_work_item (project_id, iteration_id, work_item_id, mounted_by, mounted_at)
SELECT wi.project_id, wi.iteration_id, wi.id, NULL, COALESCE(wi.updated_at, now())
  FROM work_item wi
 WHERE wi.iteration_id IS NOT NULL
ON CONFLICT (iteration_id, work_item_id) DO NOTHING;

COMMENT ON COLUMN work_item.iteration_id IS '已废弃：旧版单迭代归属，读取请改用 iteration_work_item 关联表';


-- =============================================================================
-- 3. 项目级迭代阶段开关
-- =============================================================================
CREATE TABLE project_iteration_stage_setting (
    project_id bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    stage_code varchar(32)  NOT NULL,
    enabled    boolean      NOT NULL DEFAULT true,
    updated_by bigint       REFERENCES app_user (id) ON DELETE SET NULL,
    updated_at timestamptz  NOT NULL DEFAULT now(),
    version    bigint       NOT NULL DEFAULT 0,
    CONSTRAINT pk_project_iteration_stage_setting PRIMARY KEY (project_id, stage_code),
    CONSTRAINT ck_piss_stage_code CHECK (
        stage_code IN ('DEV', 'SELF_TEST', 'INTEGRATION_TEST', 'PRODUCT_ACCEPTANCE',
                       'PRE_RELEASE_VERIFY', 'GRAY', 'RELEASED')
    )
);

COMMENT ON TABLE  project_iteration_stage_setting            IS '项目级迭代阶段启用开关；未配置时默认七阶段全启用';
COMMENT ON COLUMN project_iteration_stage_setting.project_id IS '所属项目';
COMMENT ON COLUMN project_iteration_stage_setting.stage_code IS '阶段代码，固定七阶段之一';
COMMENT ON COLUMN project_iteration_stage_setting.enabled    IS '是否启用该阶段';
COMMENT ON COLUMN project_iteration_stage_setting.updated_by IS '最后更新人，可空';
COMMENT ON COLUMN project_iteration_stage_setting.updated_at IS '最后更新时间';
COMMENT ON COLUMN project_iteration_stage_setting.version    IS '乐观锁版本号（项目级统一递增）';

-- 给现有项目补七阶段默认 Enabled=true
INSERT INTO project_iteration_stage_setting (project_id, stage_code, enabled, updated_by, updated_at)
SELECT p.id, s.stage_code, true, NULL, now()
  FROM project p
 CROSS JOIN (VALUES ('DEV'), ('SELF_TEST'), ('INTEGRATION_TEST'), ('PRODUCT_ACCEPTANCE'),
                    ('PRE_RELEASE_VERIFY'), ('GRAY'), ('RELEASED')) AS s(stage_code)
ON CONFLICT (project_id, stage_code) DO NOTHING;
