-- STEADTRACK-51：Agent 执行器节点平台化管理配置
-- 版本号原为 V23，与 main 的 V23__notification_mail_delivery.sql 冲突（Flyway 报
-- "Found more than one migration with version 23"），合并后统一改为 V28，排在 V27 之后执行。
-- 新增节点级并发上限、执行时间窗口、夜间自动推进、排空（Drain）开关、
-- 结构化运行策略（引擎/模型/门禁/交付/阶段白名单/项目亲和性/凭据引用别名）、
-- 以及配置版本与节点回传生效状态字段，保持与现有节点完全向后兼容。

ALTER TABLE ai_executor_node
    ADD COLUMN max_concurrency integer NOT NULL DEFAULT 1,
    ADD COLUMN schedule_window varchar(64),
    ADD COLUMN schedule_timezone varchar(64) NOT NULL DEFAULT 'Asia/Shanghai',
    ADD COLUMN night_auto_advance boolean NOT NULL DEFAULT false,
    ADD COLUMN drain_mode boolean NOT NULL DEFAULT false,
    ADD COLUMN runtime_config jsonb NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN config_version bigint NOT NULL DEFAULT 1,
    ADD COLUMN applied_config_version bigint,
    ADD COLUMN applied_config jsonb NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE ai_executor_node
    ADD CONSTRAINT ck_ai_executor_node_max_concurrency
        CHECK (max_concurrency BETWEEN 1 AND 10),
    ADD CONSTRAINT ck_ai_executor_node_config_version
        CHECK (config_version >= 1),
    ADD CONSTRAINT ck_ai_executor_node_applied_version
        CHECK (applied_config_version IS NULL OR applied_config_version >= 0),
    ADD CONSTRAINT ck_ai_executor_node_runtime_config_type
        CHECK (jsonb_typeof(runtime_config) = 'object'),
    ADD CONSTRAINT ck_ai_executor_node_applied_config_type
        CHECK (jsonb_typeof(applied_config) = 'object');

COMMENT ON COLUMN ai_executor_node.max_concurrency IS
    '节点最大并发执行任务数（默认 1，范围 1..10），调度层 claim 严格校验 active_jobs < max_concurrency';
COMMENT ON COLUMN ai_executor_node.schedule_window IS
    '允许自动领单的时间窗口（HH:mm-HH:mm，支持跨午夜如 22:00-08:00）；NULL 表示全天 24 小时允许';
COMMENT ON COLUMN ai_executor_node.schedule_timezone IS
    '执行时间窗口时区（IANA 时区 ID，默认 Asia/Shanghai）';
COMMENT ON COLUMN ai_executor_node.night_auto_advance IS
    '是否开启夜间自动推进：在窗口期内自动领单并推进开发→测试→验收准备→创建 MR';
COMMENT ON COLUMN ai_executor_node.drain_mode IS
    '排空/暂停领单开关：true 时不强杀正在运行的任务，完成后不再领取新任务';
COMMENT ON COLUMN ai_executor_node.runtime_config IS
    '节点平台化运行策略 JSON（执行模式、CLI 引擎、默认模型、推理强度、超时/重试、阶段白名单、项目标签、质量门禁、交付策略、凭据引用别名等，不含明文密钥）';
COMMENT ON COLUMN ai_executor_node.config_version IS
    '服务端期望配置版本号（单调递增），心跳响应下发供节点热加载比对';
COMMENT ON COLUMN ai_executor_node.applied_config_version IS
    '节点最近一次心跳上报的已生效配置版本号；旧版未上报节点为 NULL';
COMMENT ON COLUMN ai_executor_node.applied_config IS
    '节点最近一次心跳上报的已生效配置摘要（经脱敏，用于页面回显）';
