-- =============================================================================
-- V18: 全局 AI 自动化配置、项目配置继承、Cron 定时触发与跨项目任务池
--
-- 1. ai_global_config：单行全局默认配置（id 固定为 1），初始值沿用 AI 默认值。
-- 2. ai_project_config：新增配置方式、Cron 与默认启动阶段/改动类别；已有记录迁移为 CUSTOM。
-- 3. ai_item_config：持久化 BUG「修复不影响正常业务」确认状态。
-- 4. ai_job：新增触发方式、配置来源、定时首启标记；部分唯一索引兜底同一工作项仅自动首启一次。
-- 5. ai_schedule_run：定时调度槽位去重与运行摘要，跨实例/重启/同秒幂等。
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. 全局配置（单行）
-- -----------------------------------------------------------------------------
CREATE TABLE ai_global_config (
    id                       bigint       PRIMARY KEY,
    stages                   jsonb        NOT NULL
        DEFAULT '["CODING","TESTING","ACCEPTANCE","RELEASE"]'::jsonb,
    auto_advance             boolean      NOT NULL DEFAULT true,
    release_require_approval boolean      NOT NULL DEFAULT true,
    max_concurrency          integer      NOT NULL DEFAULT 1,
    stage_timeout_seconds    integer      NOT NULL DEFAULT 7200,
    max_retries              integer      NOT NULL DEFAULT 2,
    precheck_rules           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    cron_enabled             boolean      NOT NULL DEFAULT false,
    cron_expression          varchar(64)  NOT NULL DEFAULT '0 0 2 * * *',
    default_stage            varchar(16)  NOT NULL DEFAULT 'CODING',
    default_change_category  varchar(32)  NOT NULL DEFAULT 'NEW_FEATURE_LOW_RISK',
    version                  bigint       NOT NULL DEFAULT 0,
    updated_by               bigint       REFERENCES app_user (id),
    created_at               timestamptz  NOT NULL DEFAULT now(),
    updated_at               timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_global_singleton
        CHECK (id = 1),
    CONSTRAINT ck_ai_global_stages_array
        CHECK (jsonb_typeof(stages) = 'array'),
    CONSTRAINT ck_ai_global_stages_nonempty
        CHECK (jsonb_array_length(stages) > 0),
    CONSTRAINT ck_ai_global_concurrency
        CHECK (max_concurrency BETWEEN 1 AND 50),
    CONSTRAINT ck_ai_global_timeout
        CHECK (stage_timeout_seconds BETWEEN 60 AND 86400),
    CONSTRAINT ck_ai_global_retries
        CHECK (max_retries BETWEEN 0 AND 10),
    CONSTRAINT ck_ai_global_cron_expression
        CHECK (length(btrim(cron_expression)) > 0),
    CONSTRAINT ck_ai_global_default_stage
        CHECK (default_stage IN ('CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE')),
    CONSTRAINT ck_ai_global_default_change_category
        CHECK (default_change_category IN ('ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK')),
    CONSTRAINT ck_ai_global_version
        CHECK (version >= 0)
);

COMMENT ON TABLE  ai_global_config                         IS '全局 AI 自动化默认配置（STEADTRACK-34）；单行表，id 恒为 1';
COMMENT ON COLUMN ai_global_config.id                      IS '固定为 1（单行约束）';
COMMENT ON COLUMN ai_global_config.stages                  IS '全局启用阶段（按阶段顺序的 JSON 数组）';
COMMENT ON COLUMN ai_global_config.auto_advance            IS '阶段成功后是否自动推进下一阶段';
COMMENT ON COLUMN ai_global_config.release_require_approval IS '发布阶段是否需要人工确认';
COMMENT ON COLUMN ai_global_config.max_concurrency         IS '项目级最大并发任务数（1–50）';
COMMENT ON COLUMN ai_global_config.stage_timeout_seconds   IS '单阶段超时秒数（60–86400）';
COMMENT ON COLUMN ai_global_config.max_retries             IS '最大自动重试次数（0–10）';
COMMENT ON COLUMN ai_global_config.precheck_rules          IS '全局安全预检规则（仓库映射由项目独立维护）';
COMMENT ON COLUMN ai_global_config.cron_enabled            IS '全局 Cron 定时触发开关，默认关闭';
COMMENT ON COLUMN ai_global_config.cron_expression         IS '6 段 Cron 表达式（秒 分 时 日 月 周），时区固定 Asia/Shanghai';
COMMENT ON COLUMN ai_global_config.default_stage           IS '定时触发默认启动阶段，必须位于启用阶段中';
COMMENT ON COLUMN ai_global_config.default_change_category IS '定时触发默认改动类别，必须位于允许改动类别中';
COMMENT ON COLUMN ai_global_config.version                 IS '乐观锁版本号，仅系统管理员保存时递增';
COMMENT ON COLUMN ai_global_config.updated_by              IS '最近更新人用户 ID';
COMMENT ON COLUMN ai_global_config.created_at              IS '创建时间';
COMMENT ON COLUMN ai_global_config.updated_at              IS '最近更新时间';

INSERT INTO ai_global_config (
    id, stages, auto_advance, release_require_approval, max_concurrency,
    stage_timeout_seconds, max_retries, precheck_rules, cron_enabled,
    cron_expression, default_stage, default_change_category, version,
    created_at, updated_at
) VALUES (
    1,
    '["CODING","TESTING","ACCEPTANCE","RELEASE"]'::jsonb,
    true,
    true,
    1,
    7200,
    2,
    '{
      "allowedTypes": ["REQUIREMENT", "BUG"],
      "estimateThresholdHours": 16,
      "childThreshold": 5,
      "highRiskKeywords": [
        "认证", "鉴权", "权限", "登录", "密码", "支付", "计费", "扣费", "退款",
        "数据库迁移", "数据迁移", "schema 迁移", "核心架构", "架构调整", "安全漏洞",
        "数据删除", "删除数据", "不可逆", "跨项目接口", "跨项目调用"
      ],
      "allowedChangeCategories": ["ADD_FIELD", "PAGE_ADJUST", "NEW_FEATURE_LOW_RISK"],
      "repositoryUrl": "",
      "gitlabProjectId": "",
      "previewUrlTemplate": ""
    }'::jsonb,
    false,
    '0 0 2 * * *',
    'CODING',
    'NEW_FEATURE_LOW_RISK',
    0,
    now(),
    now()
);

-- -----------------------------------------------------------------------------
-- 2. 项目配置：继承全局 / 自定义
-- -----------------------------------------------------------------------------
ALTER TABLE ai_project_config
    ADD COLUMN config_mode             varchar(16) NOT NULL DEFAULT 'CUSTOM',
    ADD COLUMN cron_enabled            boolean     NOT NULL DEFAULT false,
    ADD COLUMN cron_expression         varchar(64) NOT NULL DEFAULT '0 0 2 * * *',
    ADD COLUMN default_stage           varchar(16) NOT NULL DEFAULT 'CODING',
    ADD COLUMN default_change_category varchar(32) NOT NULL DEFAULT 'NEW_FEATURE_LOW_RISK';

-- 已有记录保持原 enabled/stages/... 不变，并显式迁移为「自定义」。
-- 默认启动阶段取原启用阶段中的第一项（按 CODING → TESTING → ACCEPTANCE → RELEASE 顺序）；
-- 默认改动类别优先取原预检规则允许列表中的已知类别，避免迁移后定时预检被阻断。
UPDATE ai_project_config
   SET config_mode = 'CUSTOM',
       default_stage = CASE
           WHEN stages @> '["CODING"]'::jsonb THEN 'CODING'
           WHEN stages @> '["TESTING"]'::jsonb THEN 'TESTING'
           WHEN stages @> '["ACCEPTANCE"]'::jsonb THEN 'ACCEPTANCE'
           WHEN stages @> '["RELEASE"]'::jsonb THEN 'RELEASE'
           ELSE 'CODING'
       END,
       default_change_category = CASE
           WHEN precheck_rules->'allowedChangeCategories' ? 'NEW_FEATURE_LOW_RISK'
               THEN 'NEW_FEATURE_LOW_RISK'
           WHEN precheck_rules->'allowedChangeCategories' ? 'PAGE_ADJUST'
               THEN 'PAGE_ADJUST'
           WHEN precheck_rules->'allowedChangeCategories' ? 'ADD_FIELD'
               THEN 'ADD_FIELD'
           ELSE 'NEW_FEATURE_LOW_RISK'
       END;

ALTER TABLE ai_project_config
    ADD CONSTRAINT ck_ai_project_config_mode
        CHECK (config_mode IN ('GLOBAL', 'CUSTOM')),
    ADD CONSTRAINT ck_ai_project_config_cron_expression
        CHECK (length(btrim(cron_expression)) > 0),
    ADD CONSTRAINT ck_ai_project_config_default_stage
        CHECK (default_stage IN ('CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE')),
    ADD CONSTRAINT ck_ai_project_config_default_change_category
        CHECK (default_change_category IN ('ADD_FIELD', 'PAGE_ADJUST', 'NEW_FEATURE_LOW_RISK'));

COMMENT ON COLUMN ai_project_config.config_mode             IS '配置方式：GLOBAL 继承全局 / CUSTOM 使用项目自定义；已有记录迁移为 CUSTOM';
COMMENT ON COLUMN ai_project_config.cron_enabled            IS '项目自定义 Cron 开关（仅 CUSTOM 生效；GLOBAL 时使用全局开关并保留该值）';
COMMENT ON COLUMN ai_project_config.cron_expression         IS '项目自定义 6 段 Cron 表达式（仅 CUSTOM 生效；时区固定 Asia/Shanghai）';
COMMENT ON COLUMN ai_project_config.default_stage           IS '项目自定义默认启动阶段（仅 CUSTOM 生效）';
COMMENT ON COLUMN ai_project_config.default_change_category IS '项目自定义默认改动类别（仅 CUSTOM 生效）';

-- -----------------------------------------------------------------------------
-- 3. 工作项级 BUG 安全确认（独立于 enabled/stages 覆盖持久化）
-- -----------------------------------------------------------------------------
ALTER TABLE ai_item_config
    ADD COLUMN bug_safe_confirmed boolean NOT NULL DEFAULT false;

COMMENT ON COLUMN ai_item_config.bug_safe_confirmed IS 'BUG 工作项是否已人工确认「修复不影响正常业务」；定时触发仅处理已确认的 BUG';

-- -----------------------------------------------------------------------------
-- 4. 任务触发来源与定时首启唯一性
-- -----------------------------------------------------------------------------
ALTER TABLE ai_job
    ADD COLUMN trigger_mode    varchar(16) NOT NULL DEFAULT 'MANUAL',
    ADD COLUMN config_source   varchar(16),
    ADD COLUMN scheduled_start boolean     NOT NULL DEFAULT false;

ALTER TABLE ai_job
    ADD CONSTRAINT ck_ai_job_trigger_mode
        CHECK (trigger_mode IN ('MANUAL', 'SCHEDULED')),
    ADD CONSTRAINT ck_ai_job_config_source
        CHECK (config_source IS NULL OR config_source IN ('GLOBAL', 'CUSTOM')),
    ADD CONSTRAINT ck_ai_job_scheduled_source
        CHECK (trigger_mode <> 'SCHEDULED' OR config_source IS NOT NULL),
    ADD CONSTRAINT ck_ai_job_scheduled_start
        CHECK (NOT scheduled_start OR (trigger_mode = 'SCHEDULED' AND config_source IS NOT NULL));

-- 同一工作项最多存在一个「定时自动首启」任务（跨状态生效，作为一次性自动启动的并发兜底）。
CREATE UNIQUE INDEX uk_ai_job_scheduled_start_item
    ON ai_job (item_id)
    WHERE scheduled_start;

CREATE INDEX idx_ai_job_created_at
    ON ai_job (created_at DESC, id DESC);

COMMENT ON COLUMN ai_job.trigger_mode    IS '触发方式：MANUAL 手工/人工重试，SCHEDULED 定时触发（含后续阶段继承）';
COMMENT ON COLUMN ai_job.config_source   IS '定时任务的配置来源：GLOBAL 继承全局 / CUSTOM 项目自定义；手工任务为空';
COMMENT ON COLUMN ai_job.scheduled_start IS '是否为定时调度自动创建的首阶段任务；同一工作项最多一条';

-- -----------------------------------------------------------------------------
-- 5. 定时调度槽位去重与运行记录
-- -----------------------------------------------------------------------------
CREATE TABLE ai_schedule_run (
    id              bigserial    PRIMARY KEY,
    project_id      bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    scheduled_slot  timestamptz  NOT NULL,
    cron_expression varchar(64)  NOT NULL,
    config_source   varchar(16)  NOT NULL,
    status          varchar(16)  NOT NULL DEFAULT 'CLAIMED',
    candidate_count integer      NOT NULL DEFAULT 0,
    triggered_count integer      NOT NULL DEFAULT 0,
    skipped_count   integer      NOT NULL DEFAULT 0,
    failed_count    integer      NOT NULL DEFAULT 0,
    error_message   varchar(500),
    started_at      timestamptz  NOT NULL DEFAULT now(),
    finished_at     timestamptz,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_schedule_run_source
        CHECK (config_source IN ('GLOBAL', 'CUSTOM')),
    CONSTRAINT ck_ai_schedule_run_status
        CHECK (status IN ('CLAIMED', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_ai_schedule_run_reason
        CHECK (length(btrim(cron_expression)) > 0),
    CONSTRAINT ck_ai_schedule_run_counts
        CHECK (candidate_count >= 0 AND triggered_count >= 0
            AND skipped_count >= 0 AND failed_count >= 0)
);

CREATE UNIQUE INDEX uk_ai_schedule_run_slot
    ON ai_schedule_run (project_id, scheduled_slot);
CREATE INDEX idx_ai_schedule_run_project_slot
    ON ai_schedule_run (project_id, scheduled_slot DESC);
CREATE INDEX idx_ai_schedule_run_created_at
    ON ai_schedule_run (created_at);

COMMENT ON TABLE  ai_schedule_run                IS 'Cron 定时调度槽位领取与运行摘要（STEADTRACK-34）；唯一约束保证跨实例/重启同槽位只扫描一次';
COMMENT ON COLUMN ai_schedule_run.project_id     IS '命中项目 ID';
COMMENT ON COLUMN ai_schedule_run.scheduled_slot IS '命中的秒级调度时点（按 Asia/Shanghai 解释 Cron）';
COMMENT ON COLUMN ai_schedule_run.cron_expression IS '命中所用 Cron 表达式';
COMMENT ON COLUMN ai_schedule_run.config_source  IS '本次生效配置来源：GLOBAL / CUSTOM';
COMMENT ON COLUMN ai_schedule_run.status         IS '运行状态：CLAIMED 已领取 / COMPLETED 完成 / FAILED 整体异常';
COMMENT ON COLUMN ai_schedule_run.candidate_count IS '扫描到的候选工作项数量';
COMMENT ON COLUMN ai_schedule_run.triggered_count IS '成功创建定时任务数量';
COMMENT ON COLUMN ai_schedule_run.skipped_count  IS '跳过数量（已有历史任务、BUG 未确认、预检阻断等）';
COMMENT ON COLUMN ai_schedule_run.failed_count   IS '处理失败数量';
COMMENT ON COLUMN ai_schedule_run.error_message  IS '整体异常摘要（不含敏感信息）';
COMMENT ON COLUMN ai_schedule_run.started_at     IS '开始时间';
COMMENT ON COLUMN ai_schedule_run.finished_at    IS '结束时间';
COMMENT ON COLUMN ai_schedule_run.created_at     IS '记录创建时间';
