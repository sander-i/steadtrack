-- STEADTRACK-32 阶段任务分配与阶段工时（人工 + AI 聚合）
-- 一行 = 某个需求某阶段下某个执行人（人工成员或 AI 聚合行）
CREATE TABLE work_item_stage_assignment (
    id                   bigserial    PRIMARY KEY,
    item_id              bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    project_id           bigint       NOT NULL REFERENCES project (id),
    stage                varchar(32)  NOT NULL,
    assignee_type        varchar(16)  NOT NULL,
    user_id              bigint       REFERENCES app_user (id),
    executor_name        varchar(128),
    base_estimated_hours numeric(7,2),
    buffer_hours         numeric(7,2),
    estimated_hours      numeric(7,2),
    actual_hours         numeric(7,2),
    source               varchar(16)  NOT NULL,
    ai_job_id            bigint,
    note                 varchar(512),
    version              bigint       NOT NULL DEFAULT 0,
    created_by           bigint       REFERENCES app_user (id),
    updated_by           bigint       REFERENCES app_user (id),
    removed_at           timestamptz,
    removed_by           bigint       REFERENCES app_user (id),
    created_at           timestamptz  NOT NULL DEFAULT now(),
    updated_at           timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_stage_assign_stage CHECK (stage IN
        ('REQUIREMENT_REVIEW','REQUIREMENT_ANALYSIS','DEVELOPMENT','SELF_TEST',
         'INTEGRATION_TEST','QUALITY_CHECK','PRODUCT_ACCEPTANCE')),
    CONSTRAINT ck_stage_assign_type CHECK (assignee_type IN ('HUMAN','AI')),
    CONSTRAINT ck_stage_assign_source CHECK (source IN ('MANUAL','AI_AUTO')),
    CONSTRAINT ck_stage_assign_hours CHECK (
        (
            (base_estimated_hours IS NULL AND buffer_hours IS NULL AND estimated_hours IS NULL)
            OR (base_estimated_hours > 0 AND buffer_hours > 0
                AND buffer_hours * 5 >= base_estimated_hours
                AND estimated_hours = base_estimated_hours + buffer_hours)
        )
        AND (base_estimated_hours IS NULL OR base_estimated_hours <= 9999.99)
        AND (buffer_hours IS NULL OR buffer_hours <= 9999.99)
        AND (estimated_hours IS NULL OR estimated_hours <= 9999.99)
        AND (actual_hours IS NULL OR (actual_hours >= 0 AND actual_hours <= 9999.99))),
    CONSTRAINT ck_stage_assign_identity CHECK (
        (assignee_type = 'HUMAN' AND source = 'MANUAL' AND user_id IS NOT NULL)
        OR (assignee_type = 'AI' AND source = 'AI_AUTO' AND user_id IS NULL))
);

-- 同一阶段同一成员最多一条有效人工记录（允许被指派到多个阶段）
CREATE UNIQUE INDEX uq_stage_human_assignee
    ON work_item_stage_assignment (item_id, stage, user_id)
    WHERE assignee_type = 'HUMAN' AND removed_at IS NULL;
-- 同一阶段 AI 工时聚合为一条
CREATE UNIQUE INDEX uq_stage_ai_assignee
    ON work_item_stage_assignment (item_id, stage)
    WHERE assignee_type = 'AI' AND removed_at IS NULL;
CREATE INDEX idx_stage_assign_project_stage
    ON work_item_stage_assignment (project_id, stage);

-- AI 任务 attempt 幂等明细：按 (item_id, stage, ai_job_id, attempt_key) 唯一，
-- 用于重复回调去重、多 attempt 实际耗时累加与最新有效预估选择。
-- ai_job_id 不建外键（ai_job 由 STEADTRACK-31 提供）。
CREATE TABLE work_item_stage_ai_attempt (
    id                   bigserial    PRIMARY KEY,
    item_id              bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    stage                varchar(32)  NOT NULL,
    ai_job_id            bigint       NOT NULL,
    attempt_key          varchar(128) NOT NULL,
    actual_seconds       bigint,
    base_estimated_hours numeric(7,2),
    buffer_hours         numeric(7,2),
    estimated_hours      numeric(7,2),
    estimate_reported_at timestamptz,
    actual_reported_at   timestamptz,
    created_at           timestamptz  NOT NULL DEFAULT now(),
    updated_at           timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_stage_ai_attempt_stage CHECK (stage IN
        ('REQUIREMENT_REVIEW','REQUIREMENT_ANALYSIS','DEVELOPMENT','SELF_TEST',
         'INTEGRATION_TEST','QUALITY_CHECK','PRODUCT_ACCEPTANCE')),
    CONSTRAINT ck_stage_ai_attempt_job CHECK (ai_job_id > 0),
    CONSTRAINT ck_stage_ai_attempt_actual CHECK (actual_seconds IS NULL OR actual_seconds >= 0),
    CONSTRAINT ck_stage_ai_attempt_estimate CHECK (
        (base_estimated_hours IS NULL AND buffer_hours IS NULL AND estimated_hours IS NULL)
        OR (base_estimated_hours > 0 AND buffer_hours > 0
            AND buffer_hours * 5 >= base_estimated_hours
            AND estimated_hours = base_estimated_hours + buffer_hours
            AND base_estimated_hours <= 9999.99 AND buffer_hours <= 9999.99
            AND estimated_hours <= 9999.99)
    )
);

CREATE UNIQUE INDEX uq_stage_ai_attempt
    ON work_item_stage_ai_attempt (item_id, stage, ai_job_id, attempt_key);
CREATE INDEX idx_stage_ai_attempt_item_stage
    ON work_item_stage_ai_attempt (item_id, stage);
