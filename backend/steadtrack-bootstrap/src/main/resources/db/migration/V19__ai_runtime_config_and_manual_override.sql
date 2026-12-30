-- STEADTRACK-37：全局调度/执行运行参数持久化 + 执行器节点手动上下线覆盖。
-- 运行参数列可空：为空时回退到服务端环境变量 / 配置文件默认值。

ALTER TABLE ai_global_config
    ADD COLUMN runtime_lease_seconds integer,
    ADD COLUMN runtime_heartbeat_interval_seconds integer,
    ADD COLUMN runtime_executor_heartbeat_timeout_seconds integer,
    ADD COLUMN runtime_poll_interval_ms bigint,
    ADD COLUMN runtime_max_global_concurrency integer,
    ADD COLUMN runtime_schedule_enabled boolean,
    ADD COLUMN runtime_schedule_tick_ms bigint,
    ADD COLUMN runtime_schedule_max_slots_per_project integer;

ALTER TABLE ai_global_config
    ADD CONSTRAINT ck_ai_global_runtime_lease
        CHECK (runtime_lease_seconds IS NULL OR (runtime_lease_seconds BETWEEN 5 AND 3600)),
    ADD CONSTRAINT ck_ai_global_runtime_heartbeat_interval
        CHECK (runtime_heartbeat_interval_seconds IS NULL
            OR (runtime_heartbeat_interval_seconds BETWEEN 1 AND 3600)),
    ADD CONSTRAINT ck_ai_global_runtime_heartbeat_timeout
        CHECK (runtime_executor_heartbeat_timeout_seconds IS NULL
            OR (runtime_executor_heartbeat_timeout_seconds BETWEEN 5 AND 3600)),
    ADD CONSTRAINT ck_ai_global_runtime_poll_interval
        CHECK (runtime_poll_interval_ms IS NULL
            OR (runtime_poll_interval_ms BETWEEN 500 AND 3600000)),
    ADD CONSTRAINT ck_ai_global_runtime_max_concurrency
        CHECK (runtime_max_global_concurrency IS NULL
            OR (runtime_max_global_concurrency BETWEEN 1 AND 100)),
    ADD CONSTRAINT ck_ai_global_runtime_schedule_tick
        CHECK (runtime_schedule_tick_ms IS NULL
            OR (runtime_schedule_tick_ms BETWEEN 500 AND 3600000)),
    ADD CONSTRAINT ck_ai_global_runtime_schedule_slots
        CHECK (runtime_schedule_max_slots_per_project IS NULL
            OR (runtime_schedule_max_slots_per_project BETWEEN 1 AND 1000));

ALTER TABLE ai_executor_node
    ADD COLUMN manual_override varchar(16),
    ADD COLUMN manual_override_by bigint REFERENCES app_user(id),
    ADD COLUMN manual_override_at timestamptz,
    ADD COLUMN manual_override_reason varchar(500);

ALTER TABLE ai_executor_node
    ADD CONSTRAINT ck_ai_executor_node_manual_override
        CHECK (manual_override IS NULL OR manual_override IN ('ONLINE', 'OFFLINE'));
