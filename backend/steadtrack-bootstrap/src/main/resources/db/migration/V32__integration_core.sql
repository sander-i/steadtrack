-- =============================================================================
-- SteadTrack 六边形插件化集成治理层（Phase 1）
-- 文件: V32__integration_core.sql
-- 目标库: PostgreSQL 16
-- =============================================================================

-- =============================================================================
-- 1. 集成连接实例表（integration_connection）
-- =============================================================================
CREATE TABLE integration_connection (
    id                 bigserial    PRIMARY KEY,
    connection_key     varchar(64)  NOT NULL,
    org_id             bigint,
    scope_type         varchar(24)  NOT NULL DEFAULT 'GLOBAL',
    owner_project_id   bigint       REFERENCES project (id) ON DELETE CASCADE,
    domain             varchar(32)  NOT NULL,
    vendor             varchar(32)  NOT NULL,
    api_version        varchar(32)  NOT NULL,
    name               varchar(128) NOT NULL,
    base_url           varchar(500) NOT NULL,
    config_json        jsonb        NOT NULL DEFAULT '{}'::jsonb,
    tls_ca_cert_path   varchar(500),
    rate_limit_json    jsonb        NOT NULL DEFAULT '{}'::jsonb,
    webhook_secret_enc bytea,
    webhook_secret_iv  bytea,
    webhook_key_ver    integer,
    enabled            boolean      NOT NULL DEFAULT true,
    health_status      varchar(24)  NOT NULL DEFAULT 'UNKNOWN',
    last_checked_at    timestamptz,
    last_error         text,
    version            bigint       NOT NULL DEFAULT 0,
    created_by         bigint       REFERENCES app_user (id),
    updated_by         bigint       REFERENCES app_user (id),
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uk_ic_key             UNIQUE (connection_key),
    CONSTRAINT ck_ic_scope_type      CHECK (scope_type IN ('GLOBAL', 'PROJECT_RESTRICTED', 'PROJECT_OWNED')),
    CONSTRAINT ck_ic_owner_project   CHECK (
        (scope_type = 'PROJECT_OWNED' AND owner_project_id IS NOT NULL)
        OR (scope_type <> 'PROJECT_OWNED' AND owner_project_id IS NULL)
    ),
    CONSTRAINT ck_ic_domain          CHECK (domain IN ('SCM', 'CICD', 'KNOWLEDGE_DOC', 'NOTIFICATION')),
    CONSTRAINT ck_ic_health_status   CHECK (health_status IN ('UNKNOWN', 'HEALTHY', 'DEGRADED', 'UNHEALTHY')),
    CONSTRAINT ck_ic_config_json     CHECK (jsonb_typeof(config_json) = 'object'),
    CONSTRAINT ck_ic_rate_limit_json CHECK (jsonb_typeof(rate_limit_json) = 'object')
);

CREATE INDEX idx_ic_domain_vendor ON integration_connection (domain, vendor, api_version);
CREATE INDEX idx_ic_owner_project ON integration_connection (owner_project_id) WHERE owner_project_id IS NOT NULL;
COMMENT ON TABLE integration_connection IS '外部集成连接实例表（支持 GLOBAL / PROJECT_RESTRICTED / PROJECT_OWNED 三级可见性并预留 org_id）';
COMMENT ON COLUMN integration_connection.org_id IS '预留组织/租户 ID（当前两层权限模型下恒为 NULL）';

-- =============================================================================
-- 2. 受限连接允许项目关联表（integration_connection_project）
-- =============================================================================
CREATE TABLE integration_connection_project (
    connection_id bigint      NOT NULL REFERENCES integration_connection (id) ON DELETE CASCADE,
    project_id    bigint      NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    created_by    bigint      REFERENCES app_user (id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (connection_id, project_id)
);

CREATE INDEX idx_icp_project ON integration_connection_project (project_id);
COMMENT ON TABLE integration_connection_project IS 'PROJECT_RESTRICTED 连接的白名单项目关联表';

-- =============================================================================
-- 3. 加密凭据托管表（integration_credential）
-- =============================================================================
CREATE TABLE integration_credential (
    id                 bigserial   PRIMARY KEY,
    connection_id      bigint      NOT NULL REFERENCES integration_connection (id) ON DELETE CASCADE,
    auth_type          varchar(32) NOT NULL,
    ciphertext         bytea       NOT NULL,
    iv                 bytea       NOT NULL,
    key_version        integer     NOT NULL,
    refresh_ciphertext bytea,
    refresh_iv         bytea,
    metadata_json      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    scopes             jsonb       NOT NULL DEFAULT '[]'::jsonb,
    expires_at         timestamptz,
    rotated_at         timestamptz NOT NULL DEFAULT now(),
    updated_by         bigint      REFERENCES app_user (id),
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uk_icred_conn      UNIQUE (connection_id),
    CONSTRAINT ck_icred_auth_type CHECK (auth_type IN ('PAT', 'BASIC_API_TOKEN', 'OAUTH2_REFRESH', 'GITHUB_APP_INSTALLATION', 'NONE')),
    CONSTRAINT ck_icred_scopes    CHECK (jsonb_typeof(scopes) = 'array')
);

COMMENT ON TABLE integration_credential IS '集成凭据信封加密托管表（AES-256-GCM，AAD 绑定 connection_id/key_version）';

-- =============================================================================
-- 4. 项目级集成绑定表（project_integration_binding）
-- =============================================================================
CREATE TABLE project_integration_binding (
    id            bigserial    PRIMARY KEY,
    project_id    bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    connection_id bigint       NOT NULL REFERENCES integration_connection (id) ON DELETE RESTRICT,
    domain        varchar(32)  NOT NULL,
    binding_role  varchar(32)  NOT NULL DEFAULT 'PRIMARY',
    external_ref  varchar(500) NOT NULL,
    external_id   varchar(255),
    config_json   jsonb        NOT NULL DEFAULT '{}'::jsonb,
    enabled       boolean      NOT NULL DEFAULT true,
    version       bigint       NOT NULL DEFAULT 0,
    updated_by    bigint       REFERENCES app_user (id),
    created_at    timestamptz  NOT NULL DEFAULT now(),
    updated_at    timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uk_pib_proj_domain_role UNIQUE (project_id, domain, binding_role),
    CONSTRAINT ck_pib_domain           CHECK (domain IN ('SCM', 'CICD', 'KNOWLEDGE_DOC', 'NOTIFICATION')),
    CONSTRAINT ck_pib_config_json      CHECK (jsonb_typeof(config_json) = 'object')
);

CREATE INDEX idx_pib_conn ON project_integration_binding (connection_id);
CREATE INDEX idx_pib_ext  ON project_integration_binding (domain, external_ref);
COMMENT ON TABLE project_integration_binding IS '项目与外部资源（仓库/Jenkins Job/Docmost 空间等）的统一绑定关系表';

-- =============================================================================
-- 5. CI/CD 触发权限策略表（project_cicd_trigger_policy）
-- =============================================================================
CREATE TABLE project_cicd_trigger_policy (
    id                   bigserial   PRIMARY KEY,
    project_id           bigint      NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    binding_id           bigint      NOT NULL REFERENCES project_integration_binding (id) ON DELETE CASCADE,
    env_key              varchar(64) NOT NULL DEFAULT 'default',
    allowed_roles        jsonb       NOT NULL DEFAULT '["ADMIN","OWNER"]'::jsonb,
    allowed_user_ids     jsonb       NOT NULL DEFAULT '[]'::jsonb,
    allowed_job_patterns jsonb       NOT NULL DEFAULT '[]'::jsonb,
    enabled              boolean     NOT NULL DEFAULT true,
    version              bigint      NOT NULL DEFAULT 0,
    updated_by           bigint      REFERENCES app_user (id),
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uk_pctp_binding_env  UNIQUE (binding_id, env_key),
    CONSTRAINT ck_pctp_roles_arr    CHECK (jsonb_typeof(allowed_roles) = 'array'),
    CONSTRAINT ck_pctp_users_arr    CHECK (jsonb_typeof(allowed_user_ids) = 'array'),
    CONSTRAINT ck_pctp_patterns_arr CHECK (jsonb_typeof(allowed_job_patterns) = 'array')
);

CREATE INDEX idx_pctp_project ON project_cicd_trigger_policy (project_id, env_key);
COMMENT ON TABLE project_cicd_trigger_policy IS 'CI/CD 构建触发权限策略表：支持按环境（env_key）配置允许触发的 ProjectRole 与用户白名单';

-- =============================================================================
-- 6. Webhook 入站幂等收件箱（integration_webhook_inbox）
-- =============================================================================
CREATE TABLE integration_webhook_inbox (
    id                   bigserial    PRIMARY KEY,
    connection_id        bigint       REFERENCES integration_connection (id) ON DELETE SET NULL,
    vendor               varchar(32)  NOT NULL,
    external_delivery_id varchar(192) NOT NULL,
    event_type           varchar(128) NOT NULL,
    signature_valid      boolean      NOT NULL,
    headers_redacted     jsonb        NOT NULL DEFAULT '{}'::jsonb,
    payload              jsonb        NOT NULL DEFAULT '{}'::jsonb,
    normalized_event     jsonb,
    status               varchar(24)  NOT NULL DEFAULT 'PENDING',
    error_message        text,
    trace_id             varchar(64),
    received_at          timestamptz  NOT NULL DEFAULT now(),
    processed_at         timestamptz,
    CONSTRAINT uk_iwi_conn_delivery UNIQUE (connection_id, external_delivery_id),
    CONSTRAINT ck_iwi_status        CHECK (status IN ('PENDING', 'PROCESSED', 'IGNORED', 'FAILED'))
);

CREATE INDEX idx_iwi_status_received ON integration_webhook_inbox (status, received_at);
COMMENT ON TABLE integration_webhook_inbox IS 'Webhook 入站验签与幂等去重收件箱';

-- =============================================================================
-- 7. 集成出站审计日志表（integration_audit_log）
-- =============================================================================
CREATE TABLE integration_audit_log (
    id                   bigserial    PRIMARY KEY,
    trace_id             varchar(64),
    connection_id        bigint       REFERENCES integration_connection (id) ON DELETE SET NULL,
    project_id           bigint       REFERENCES project (id) ON DELETE SET NULL,
    domain               varchar(32)  NOT NULL,
    vendor               varchar(32)  NOT NULL,
    operation            varchar(128) NOT NULL,
    http_method          varchar(16),
    target_path_redacted varchar(512),
    http_status          integer,
    outcome              varchar(24)  NOT NULL,
    duration_ms          bigint,
    error_kind           varchar(48),
    actor_id             bigint       REFERENCES app_user (id),
    created_at           timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ial_outcome CHECK (outcome IN ('SUCCESS', 'RETRY', 'CIRCUIT_OPEN', 'RATE_LIMITED', 'FAILED'))
);

CREATE INDEX idx_ial_conn_time ON integration_audit_log (connection_id, created_at DESC);
CREATE INDEX idx_ial_trace     ON integration_audit_log (trace_id) WHERE trace_id IS NOT NULL;
COMMENT ON TABLE integration_audit_log IS '集成调用脱敏审计日志表（按保留天数定时清理）';
