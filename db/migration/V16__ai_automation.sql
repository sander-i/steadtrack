-- =============================================================================
-- SteadTrack 项目管理服务 —— AI 自动化配置、预检、任务队列与执行器（STEADTRACK-31）
-- 文件: V16__ai_automation.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql、V8__notification.sql、V12__bug_verification.sql
--
-- 设计要点:
--   * 旧项目不写 ai_project_config 行也能工作：应用层按默认值（enabled=false）解释。
--   * 队列使用 PostgreSQL + FOR UPDATE SKIP LOCKED，不引入外部 MQ。
--   * 同一工作项同一时间最多一个活动任务（QUEUED / RUNNING / WAITING_APPROVAL）。
--   * 执行器 Service Token 仅存 SHA-256 哈希，明文不落库、不写日志。
--   * ai_job_event 只追加；job_id 可空，用于记录项目/需求级配置审计事件。
-- =============================================================================

-- =============================================================================
-- 1. 项目级 AI 配置
-- =============================================================================
CREATE TABLE ai_project_config (
    project_id              bigint       PRIMARY KEY REFERENCES project (id) ON DELETE CASCADE,
    enabled                 boolean      NOT NULL DEFAULT false,
    stages                  jsonb        NOT NULL DEFAULT '["CODING","TESTING","ACCEPTANCE","RELEASE"]'::jsonb,
    auto_advance            boolean      NOT NULL DEFAULT true,
    release_require_approval boolean     NOT NULL DEFAULT true,
    max_concurrency         integer      NOT NULL DEFAULT 1,
    stage_timeout_seconds   integer      NOT NULL DEFAULT 7200,
    max_retries             integer      NOT NULL DEFAULT 2,
    precheck_rules          jsonb        NOT NULL DEFAULT '{}'::jsonb,
    version                 bigint       NOT NULL DEFAULT 0,
    updated_by              bigint       REFERENCES app_user (id),
    created_at              timestamptz  NOT NULL DEFAULT now(),
    updated_at              timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_project_concurrency CHECK (max_concurrency BETWEEN 1 AND 50),
    CONSTRAINT ck_ai_project_timeout     CHECK (stage_timeout_seconds BETWEEN 60 AND 86400),
    CONSTRAINT ck_ai_project_retries     CHECK (max_retries BETWEEN 0 AND 10),
    CONSTRAINT ck_ai_project_stages      CHECK (jsonb_typeof(stages) = 'array')
);

COMMENT ON TABLE  ai_project_config                           IS '项目级 AI 自动化配置（STEADTRACK-31）；无记录时应用层按默认关闭解释';
COMMENT ON COLUMN ai_project_config.enabled                   IS 'AI 自动化总开关，默认 false';
COMMENT ON COLUMN ai_project_config.stages                    IS '默认开启阶段集合（CODING/TESTING/ACCEPTANCE/RELEASE）';
COMMENT ON COLUMN ai_project_config.auto_advance              IS '阶段成功后是否自动进入下一已启用阶段';
COMMENT ON COLUMN ai_project_config.release_require_approval  IS '发布前是否需要负责人人工确认合并';
COMMENT ON COLUMN ai_project_config.max_concurrency           IS '项目内最大并发运行任务数';
COMMENT ON COLUMN ai_project_config.stage_timeout_seconds     IS '单阶段超时秒数，默认 7200';
COMMENT ON COLUMN ai_project_config.max_retries               IS '失败自动重试次数，默认 2';
COMMENT ON COLUMN ai_project_config.precheck_rules            IS '安全预检规则 JSON（允许类型、阈值、高风险关键词、改动类别、仓库/GitLab/预览映射）';
COMMENT ON COLUMN ai_project_config.version                   IS '乐观锁版本号（ETag/If-Match）';

-- =============================================================================
-- 2. 需求级 AI 覆盖
-- =============================================================================
CREATE TABLE ai_item_config (
    item_id     bigint       PRIMARY KEY REFERENCES work_item (id) ON DELETE CASCADE,
    project_id  bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    enabled     boolean,
    stages      jsonb,
    reason      varchar(500),
    updated_by  bigint       REFERENCES app_user (id),
    version     bigint       NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_item_stages_type CHECK (stages IS NULL OR jsonb_typeof(stages) = 'object')
);

COMMENT ON TABLE  ai_item_config          IS '工作项级 AI 自动化覆盖（STEADTRACK-31）；仅影响当前工作项';
COMMENT ON COLUMN ai_item_config.enabled  IS 'NULL=继承项目；true/false=覆盖总开关';
COMMENT ON COLUMN ai_item_config.stages   IS 'NULL=继承项目阶段；对象形式 {阶段: INHERIT|ENABLED|DISABLED}';
COMMENT ON COLUMN ai_item_config.reason   IS '覆盖原因';

CREATE INDEX idx_ai_item_config_project ON ai_item_config (project_id);

-- =============================================================================
-- 3. 预检记录（只追加）
-- =============================================================================
CREATE TABLE ai_precheck_record (
    id             bigserial    PRIMARY KEY,
    item_id        bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    project_id     bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    result         varchar(8)   NOT NULL,
    rule_version   varchar(32)  NOT NULL,
    checks         jsonb        NOT NULL DEFAULT '[]'::jsonb,
    input_snapshot jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_by     bigint       NOT NULL REFERENCES app_user (id),
    created_at     timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_precheck_result CHECK (result IN ('PASS', 'BLOCK'))
);

COMMENT ON TABLE  ai_precheck_record                IS 'AI 自动化前置安全预检记录（只追加）；用于展示与审计';
COMMENT ON COLUMN ai_precheck_record.result         IS 'PASS 通过 / BLOCK 阻断';
COMMENT ON COLUMN ai_precheck_record.rule_version   IS '规则版本';
COMMENT ON COLUMN ai_precheck_record.checks         IS '逐条规则结果 [{ruleKey,status,message,evidence}]';
COMMENT ON COLUMN ai_precheck_record.input_snapshot IS '预检输入快照（含 inputFingerprint，用于判断是否失效）';

CREATE INDEX idx_ai_precheck_item_time ON ai_precheck_record (item_id, created_at DESC, id DESC);

-- =============================================================================
-- 4. AI 任务队列
-- =============================================================================
CREATE TABLE ai_job (
    id                bigserial    PRIMARY KEY,
    project_id        bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    item_id           bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    stage             varchar(16)  NOT NULL,
    status            varchar(20)  NOT NULL,
    attempt           integer      NOT NULL DEFAULT 1,
    idempotency_key   varchar(128) UNIQUE,
    payload           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    result            jsonb        NOT NULL DEFAULT '{}'::jsonb,
    error_code        varchar(32),
    error_message     text,
    lease_owner       varchar(128),
    lease_expires_at  timestamptz,
    heartbeat_at      timestamptz,
    next_attempt_at   timestamptz,
    cancel_requested  boolean      NOT NULL DEFAULT false,
    cancellation_reason text,
    started_at        timestamptz,
    finished_at       timestamptz,
    created_by        bigint       NOT NULL REFERENCES app_user (id),
    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_job_stage  CHECK (stage IN ('CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE')),
    CONSTRAINT ck_ai_job_status CHECK (status IN (
        'PRECHECKING', 'QUEUED', 'RUNNING', 'WAITING_APPROVAL', 'WAITING_HUMAN',
        'SUCCEEDED', 'FAILED', 'CANCELED'
    )),
    CONSTRAINT ck_ai_job_attempt CHECK (attempt >= 1)
);

COMMENT ON TABLE  ai_job                   IS 'AI 自动化阶段任务队列（STEADTRACK-31）';
COMMENT ON COLUMN ai_job.stage             IS '阶段：CODING/TESTING/ACCEPTANCE/RELEASE';
COMMENT ON COLUMN ai_job.status            IS '状态：PRECHECKING/QUEUED/RUNNING/WAITING_APPROVAL/WAITING_HUMAN/SUCCEEDED/FAILED/CANCELED';
COMMENT ON COLUMN ai_job.attempt           IS '执行尝试序号（人工重试创建新任务并递增）';
COMMENT ON COLUMN ai_job.idempotency_key   IS '调用方幂等键，全局唯一';
COMMENT ON COLUMN ai_job.payload           IS '命令参数白名单 JSON（不含用户任意 shell 拼接）';
COMMENT ON COLUMN ai_job.result            IS '阶段结果 JSON（预览地址、MR、merge commit、测试报告等）';
COMMENT ON COLUMN ai_job.lease_owner       IS '当前租约持有者（执行器节点名）';
COMMENT ON COLUMN ai_job.lease_expires_at  IS '租约过期时间，过期后由回收任务处理';
COMMENT ON COLUMN ai_job.heartbeat_at      IS '最近续租/心跳时间';
COMMENT ON COLUMN ai_job.next_attempt_at   IS '自动重试最早可再次领取时间（指数退避）';
COMMENT ON COLUMN ai_job.cancel_requested  IS 'RUNNING 任务是否已请求取消，执行器在安全点终止';
COMMENT ON COLUMN ai_job.created_by        IS '触发人（用户 ID），用作审计与工作项事件 actor';

CREATE INDEX idx_ai_job_status_created ON ai_job (status, created_at);
CREATE INDEX idx_ai_job_item_status    ON ai_job (item_id, status);
CREATE INDEX idx_ai_job_project_status ON ai_job (project_id, status);

-- 同一工作项同一时间最多一个活动任务；WAITING_HUMAN 视为等待人工的收尾态，不占活动槽。
CREATE UNIQUE INDEX uk_ai_job_active_item
    ON ai_job (item_id)
    WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL');

-- =============================================================================
-- 5. 任务事件（只追加）
-- =============================================================================
CREATE TABLE ai_job_event (
    id          bigserial    PRIMARY KEY,
    job_id      bigint       REFERENCES ai_job (id) ON DELETE CASCADE,
    project_id  bigint       REFERENCES project (id) ON DELETE CASCADE,
    seq         integer      NOT NULL DEFAULT 1,
    event_type  varchar(48)  NOT NULL,
    message     text         NOT NULL,
    data        jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at  timestamptz  NOT NULL DEFAULT now()
);

COMMENT ON TABLE  ai_job_event            IS 'AI 任务/配置审计事件（只追加）；job_id 可空用于配置变更审计';
COMMENT ON COLUMN ai_job_event.seq        IS '同一任务内的事件序号，从 1 递增';
COMMENT ON COLUMN ai_job_event.event_type  IS '事件类型：JOB_CREATED/STAGE_STARTED/STAGE_SUCCEEDED/STAGE_FAILED/CONFIG_UPDATED 等';
COMMENT ON COLUMN ai_job_event.data        IS '事件附加数据（执行器、耗时、MR、提交、预览链接等；不含密钥）';

CREATE INDEX idx_ai_job_event_job_seq   ON ai_job_event (job_id, seq);
CREATE INDEX idx_ai_job_event_project   ON ai_job_event (project_id, created_at DESC, id DESC);
CREATE UNIQUE INDEX uk_ai_job_event_seq ON ai_job_event (job_id, seq) WHERE job_id IS NOT NULL;

-- =============================================================================
-- 6. 执行器节点
-- =============================================================================
CREATE TABLE ai_executor_node (
    id                bigserial    PRIMARY KEY,
    name              varchar(64)  NOT NULL UNIQUE,
    token_hash        char(64)     NOT NULL UNIQUE,
    status            varchar(16)  NOT NULL DEFAULT 'OFFLINE',
    capabilities      jsonb        NOT NULL DEFAULT '{}'::jsonb,
    last_heartbeat_at timestamptz,
    active_jobs       integer      NOT NULL DEFAULT 0,
    created_at        timestamptz  NOT NULL DEFAULT now(),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_executor_status CHECK (status IN ('ONLINE', 'OFFLINE', 'DISABLED')),
    CONSTRAINT ck_ai_executor_active CHECK (active_jobs >= 0)
);

COMMENT ON TABLE  ai_executor_node                   IS 'AI 执行器节点（STEADTRACK-31）；Service Token 仅哈希入库';
COMMENT ON COLUMN ai_executor_node.token_hash        IS 'Service Token 的 SHA-256 十六进制哈希，明文不落库';
COMMENT ON COLUMN ai_executor_node.status            IS 'ONLINE/OFFLINE/DISABLED';
COMMENT ON COLUMN ai_executor_node.capabilities      IS '执行器能力 JSON（例如可执行阶段、仓库列表）';
COMMENT ON COLUMN ai_executor_node.last_heartbeat_at IS '最近心跳时间；超时视为离线';
COMMENT ON COLUMN ai_executor_node.active_jobs       IS '当前持有租约的任务数';

-- =============================================================================
-- 7. 站内通知：新增 AI_AUTOMATION 类型
-- =============================================================================
ALTER TABLE notification DROP CONSTRAINT ck_notification_type;

ALTER TABLE notification
    ADD CONSTRAINT ck_notification_type CHECK (type IN (
        'ASSIGNED', 'STATE_CHANGED', 'COMMENTED', 'MENTIONED', 'RESTORED',
        'VERIFICATION', 'AI_AUTOMATION'
    ));

COMMENT ON COLUMN notification.type IS '类型：ASSIGNED/STATE_CHANGED/COMMENTED/MENTIONED/RESTORED/VERIFICATION/AI_AUTOMATION；MENTIONED 与 COMMENTED 互斥';
