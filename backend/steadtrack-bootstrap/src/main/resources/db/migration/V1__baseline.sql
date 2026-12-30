-- =============================================================================
-- SteadTrack 项目管理服务 —— 初始化表结构
-- 文件: V1__baseline.sql
-- 目标库: PostgreSQL 16
--
-- 对齐上游:
--   docs/2026-12-06-SteadTrack-架构设计.md §8.2（表定义以此为准）
--   需求文档 §7（核心表草图）
--
-- 约定（与架构设计一致）:
--   * 主键 bigint / bigserial（单机单库，不用 Snowflake）。
--   * 时间列一律 timestamptz；业务时区 Asia/Shanghai，月界在 Java 侧算好传参（ADR-10）。
--   * 枚举 varchar + CHECK；枚举值为大写（REQUIREMENT/BUG/TASK、P0..P3、ACTIVE/DISABLED），
--     仅状态类别 category 用小写（todo/doing/done/canceled，需求 §7 明确）。
--   * 软删除 deleted_at timestamptz NULL。
--   * 乐观锁 version bigint。
--
-- ⚠ 部署权限要求:
--   1. CREATE EXTENSION pg_trgm 需要扩展可用；非超级用户通常可建（trusted 扩展）。
--      若失败，请 DBA 预建后再执行本文件。
--   2. 本文件不执行 ALTER DATABASE SET timezone（需库 owner）；时区由应用连接池
--      SET TIME ZONE 'Asia/Shanghai' 保证（架构设计 §5.8.1）。
--
-- 索引不在本文件，见 V3__work_item_indexes.sql（架构设计 §8.4 的拆分约定）。
-- =============================================================================

CREATE EXTENSION IF NOT EXISTS pg_trgm;


-- =============================================================================
-- 1. 用户与认证
-- =============================================================================

-- 1.1 用户  (FR-USER-01 / FR-USER-02)
CREATE TABLE app_user (
    id              bigserial    PRIMARY KEY,
    username        varchar(64)  NOT NULL,
    username_lower  varchar(64)  NOT NULL,              -- 唯一性用，避免 citext 扩展依赖
    password_hash   varchar(100) NOT NULL,              -- BCrypt 60 字符，留余量
    display_name    varchar(64)  NOT NULL,
    email           varchar(128),
    avatar_url      varchar(512),
    status          varchar(16)  NOT NULL DEFAULT 'ACTIVE',
    system_admin    boolean      NOT NULL DEFAULT false,
    last_login_at   timestamptz,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    deleted_at      timestamptz,
    CONSTRAINT ck_app_user_status CHECK (status IN ('ACTIVE', 'DISABLED'))
);

-- 唯一性约束放在 V1（V2 的种子插入依赖 ON CONFLICT (username_lower) 需要它先存在）
CREATE UNIQUE INDEX uk_app_user_username_lower ON app_user (username_lower);
CREATE UNIQUE INDEX uk_app_user_email          ON app_user (lower(email)) WHERE email IS NOT NULL;

COMMENT ON TABLE  app_user                IS '用户账号表（§5 角色：系统管理员/项目负责人/成员/只读，项目级角色在 project_member）';
COMMENT ON COLUMN app_user.id             IS '主键，bigserial 自增';
COMMENT ON COLUMN app_user.username       IS '登录名，展示用原始大小写';
COMMENT ON COLUMN app_user.username_lower IS '登录名小写归一，唯一性判断用';
COMMENT ON COLUMN app_user.password_hash  IS 'BCrypt 哈希，$2a$ 前缀';
COMMENT ON COLUMN app_user.display_name   IS '昵称/显示名';
COMMENT ON COLUMN app_user.email          IS '邮箱，可空，非空时唯一（大小写不敏感）';
COMMENT ON COLUMN app_user.avatar_url     IS '头像 URL';
COMMENT ON COLUMN app_user.status         IS '账号状态：ACTIVE 正常 / DISABLED 停用；停用不可登录，历史保留';
COMMENT ON COLUMN app_user.system_admin   IS '系统管理员标记（全局角色），为 true 时对所有项目放行（架构设计 §5.5）';
COMMENT ON COLUMN app_user.last_login_at  IS '最近登录成功时间';
COMMENT ON COLUMN app_user.created_at     IS '创建时间';
COMMENT ON COLUMN app_user.updated_at     IS '更新时间，触发器维护';
COMMENT ON COLUMN app_user.deleted_at     IS '软删除时间，NULL 未删除';

-- 1.2 刷新令牌  (FR-AUTH-01 / FR-AUTH-02)
CREATE TABLE refresh_token (
    id             bigserial    PRIMARY KEY,
    user_id        bigint       NOT NULL REFERENCES app_user (id),
    token_hash     char(64)     NOT NULL,               -- sha256 hex
    family_id      uuid         NOT NULL,               -- 同一登录链共享，用于复用检测
    issued_at      timestamptz  NOT NULL DEFAULT now(),
    expires_at     timestamptz  NOT NULL,
    revoked_at     timestamptz,
    replaced_by    bigint       REFERENCES refresh_token (id),
    revoke_reason  varchar(32),
    user_agent     varchar(256),
    ip             inet,
    CONSTRAINT ck_refresh_token_reason CHECK (
        revoke_reason IS NULL OR revoke_reason IN ('LOGOUT', 'ROTATED', 'REUSE', 'ADMIN', 'PASSWORD_CHANGED', 'EXPIRED')
    ),
    CONSTRAINT ck_refresh_token_expiry CHECK (expires_at > issued_at)
);

COMMENT ON TABLE  refresh_token               IS '刷新令牌表（FR-AUTH-01/02）；只存 SHA-256 哈希，明文仅在 Cookie 中出现';
COMMENT ON COLUMN refresh_token.id            IS '主键';
COMMENT ON COLUMN refresh_token.user_id       IS '所属用户';
COMMENT ON COLUMN refresh_token.token_hash    IS '令牌 SHA-256 十六进制串（64 字符），唯一';
COMMENT ON COLUMN refresh_token.family_id     IS '令牌族 ID，一次登录一个 UUID，旋转后沿用；用于复用检测时吊销整族';
COMMENT ON COLUMN refresh_token.issued_at     IS '签发时间';
COMMENT ON COLUMN refresh_token.expires_at    IS '过期时间，默认签发 + 7 天';
COMMENT ON COLUMN refresh_token.revoked_at    IS '吊销时间，NULL 表示仍有效';
COMMENT ON COLUMN refresh_token.replaced_by   IS '轮换后的新令牌 ID（形成链，便于审计）';
COMMENT ON COLUMN refresh_token.revoke_reason IS '吊销原因：LOGOUT/ROTATED/REUSE/ADMIN/PASSWORD_CHANGED/EXPIRED';
COMMENT ON COLUMN refresh_token.user_agent    IS '签发时 UA';
COMMENT ON COLUMN refresh_token.ip            IS '签发时客户端 IP';

-- 1.3 登录失败计数  (FR-AUTH-03)
--   以 username_lower 为唯一键（架构设计 §5.1.3），原子 upsert 累加，不按 ip 分维度。
CREATE TABLE login_attempt (
    username_lower varchar(64)  PRIMARY KEY,
    fail_count     smallint     NOT NULL DEFAULT 0,
    locked_until   timestamptz,
    last_failed_at timestamptz  NOT NULL DEFAULT now(),
    last_ip        inet,
    CONSTRAINT ck_login_attempt_count CHECK (fail_count >= 0)
);

COMMENT ON TABLE  login_attempt                IS '登录失败计数表（FR-AUTH-03）；主键为小写用户名，一次原子 upsert 完成累加与锁定';
COMMENT ON COLUMN login_attempt.username_lower IS '小写归一用户名，防大小写绕过';
COMMENT ON COLUMN login_attempt.fail_count     IS '连续失败次数，达 5 触发锁定并清零';
COMMENT ON COLUMN login_attempt.locked_until   IS '锁定截止时间；非空且 > now() 时登录返回 423';
COMMENT ON COLUMN login_attempt.last_failed_at IS '最近一次失败时间';
COMMENT ON COLUMN login_attempt.last_ip        IS '最近一次失败来源 IP';

-- 1.4 用户偏好  (FR-LIST-01)
CREATE TABLE user_preference (
    user_id         bigint       PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
    list_columns    jsonb        NOT NULL DEFAULT '{}'::jsonb,
    board_settings  jsonb        NOT NULL DEFAULT '{}'::jsonb,
    extra           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_user_preference_list_columns   CHECK (jsonb_typeof(list_columns) = 'object'),
    CONSTRAINT ck_user_preference_board_settings CHECK (jsonb_typeof(board_settings) = 'object'),
    CONSTRAINT ck_user_preference_extra          CHECK (jsonb_typeof(extra) = 'object')
);

COMMENT ON TABLE  user_preference                IS '用户偏好表（FR-LIST-01）；一用户一行';
COMMENT ON COLUMN user_preference.user_id        IS '主键兼外键';
COMMENT ON COLUMN user_preference.list_columns   IS '列表列配置，JSON 对象，如 {"order":["title","state"],"hidden":["module"]}';
COMMENT ON COLUMN user_preference.board_settings IS '看板偏好（默认泳道、列内排序）';
COMMENT ON COLUMN user_preference.extra          IS '预留扩展位';
COMMENT ON COLUMN user_preference.updated_at     IS '更新时间';


-- =============================================================================
-- 2. 项目与成员
-- =============================================================================

-- 2.1 项目  (FR-PROJ-01 / FR-PROJ-04)
CREATE TABLE project (
    id           bigserial    PRIMARY KEY,
    key          varchar(10)  NOT NULL,
    name         varchar(128) NOT NULL,
    description  text,
    owner_id     bigint       NOT NULL REFERENCES app_user (id),
    status       varchar(16)  NOT NULL DEFAULT 'ACTIVE',
    seq_counter  bigint       NOT NULL DEFAULT 0,
    archived_at  timestamptz,
    created_at   timestamptz  NOT NULL DEFAULT now(),
    updated_at   timestamptz  NOT NULL DEFAULT now(),
    deleted_at   timestamptz,
    CONSTRAINT ck_project_key    CHECK (key ~ '^[A-Z]{2,10}$'),
    CONSTRAINT ck_project_status CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    CONSTRAINT ck_project_seq    CHECK (seq_counter >= 0)
);

COMMENT ON TABLE  project              IS '项目表（FR-PROJ-01/04）；key 全局唯一，是工作项编号前缀';
COMMENT ON COLUMN project.id           IS '主键';
COMMENT ON COLUMN project.key          IS '项目键，2–10 位大写字母，全局唯一，如 PAY';
COMMENT ON COLUMN project.name         IS '项目名称';
COMMENT ON COLUMN project.description  IS '项目描述';
COMMENT ON COLUMN project.owner_id     IS '项目负责人（用户 ID）';
COMMENT ON COLUMN project.status       IS '项目状态：ACTIVE 进行中 / ARCHIVED 已归档（只读，不在默认列表）';
COMMENT ON COLUMN project.seq_counter  IS '工作项取号计数器，只增不减；并发取号见架构设计 §5.6';
COMMENT ON COLUMN project.archived_at  IS '归档时间';
COMMENT ON COLUMN project.created_at   IS '创建时间';
COMMENT ON COLUMN project.updated_at   IS '更新时间，触发器维护';
COMMENT ON COLUMN project.deleted_at   IS '软删除时间';

-- 2.2 项目成员  (FR-PROJ-02)
CREATE TABLE project_member (
    project_id  bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    user_id     bigint       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    role        varchar(16)  NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, user_id),
    CONSTRAINT ck_project_member_role CHECK (role IN ('ADMIN', 'OWNER', 'MEMBER', 'VIEWER'))
);

COMMENT ON TABLE  project_member            IS '项目成员表（FR-PROJ-02）；复合主键 (project_id, user_id)';
COMMENT ON COLUMN project_member.project_id IS '项目 ID';
COMMENT ON COLUMN project_member.user_id    IS '用户 ID';
COMMENT ON COLUMN project_member.role       IS '项目内角色：ADMIN 管理员 / OWNER 负责人 / MEMBER 成员 / VIEWER 只读';
COMMENT ON COLUMN project_member.created_at IS '加入时间';


-- =============================================================================
-- 3. 状态配置与工作项
-- =============================================================================

-- 3.1 状态配置  (FR-PROJ-03)
--   active 表示启用/停用（停用而非删除，保护历史引用），不使用 deleted_at。
CREATE TABLE workflow_state (
    id          bigserial    PRIMARY KEY,
    project_id  bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    name        varchar(32)  NOT NULL,
    category    varchar(16)  NOT NULL,
    sort        int          NOT NULL DEFAULT 0,
    active      boolean      NOT NULL DEFAULT true,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_state_category CHECK (category IN ('todo', 'doing', 'done', 'canceled'))
);

COMMENT ON TABLE  workflow_state            IS '项目状态配置表（FR-PROJ-03）；类别锁定 4 类，状态名可自定义';
COMMENT ON COLUMN workflow_state.id         IS '主键';
COMMENT ON COLUMN workflow_state.project_id IS '所属项目';
COMMENT ON COLUMN workflow_state.name       IS '状态名，项目内唯一';
COMMENT ON COLUMN workflow_state.category   IS '状态类别：todo/doing/done/canceled；统计口径依赖此列，创建后不可改（ADR-09）';
COMMENT ON COLUMN workflow_state.sort       IS '看板列顺序，升序';
COMMENT ON COLUMN workflow_state.active     IS '是否启用；停用而非删除，保护历史区间引用';
COMMENT ON COLUMN workflow_state.created_at IS '创建时间';
COMMENT ON COLUMN workflow_state.updated_at IS '更新时间，触发器维护';

-- 3.2 工作项  (FR-ITEM-01~10)
CREATE TABLE work_item (
    id              bigserial    PRIMARY KEY,
    project_id      bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    seq             bigint       NOT NULL,
    item_key        varchar(24)  NOT NULL,              -- KEY-序号
    type            varchar(16)  NOT NULL,
    parent_id       bigint       REFERENCES work_item (id),
    title           varchar(256) NOT NULL,
    description     text,
    state_id        bigint       NOT NULL REFERENCES workflow_state (id),
    priority        varchar(8)   NOT NULL DEFAULT 'P2',
    severity        varchar(16),
    assignee_id     bigint       REFERENCES app_user (id) ON DELETE SET NULL,
    reporter_id     bigint       NOT NULL REFERENCES app_user (id),
    module          varchar(64),
    labels          text[]       NOT NULL DEFAULT '{}',
    estimate_hours  numeric(6,2),
    start_date      date,
    due_date        date,
    version         bigint       NOT NULL DEFAULT 0,
    closed_at       timestamptz,                        -- 进入 done 类别的时间（冗余加速）
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    deleted_at      timestamptz,
    CONSTRAINT ck_item_type     CHECK (type IN ('REQUIREMENT', 'BUG', 'TASK')),
    CONSTRAINT ck_item_priority CHECK (priority IN ('P0', 'P1', 'P2', 'P3')),
    CONSTRAINT ck_item_severity CHECK (
        (type = 'BUG' AND severity IS NOT NULL AND severity IN ('blocker', 'critical', 'major', 'minor'))
     OR (type <> 'BUG' AND severity IS NULL)
    ),
    CONSTRAINT ck_item_title    CHECK (length(btrim(title)) BETWEEN 1 AND 256),
    CONSTRAINT ck_item_seq      CHECK (seq > 0),
    CONSTRAINT ck_item_estimate CHECK (estimate_hours IS NULL OR estimate_hours >= 0),
    CONSTRAINT ck_item_dates    CHECK (due_date IS NULL OR start_date IS NULL OR due_date >= start_date),
    CONSTRAINT ck_item_parent   CHECK (parent_id IS NULL OR parent_id <> id)
);

COMMENT ON TABLE  work_item                IS '工作项表（需求/Bug/任务，FR-ITEM-01~10）；软删除后从列表与统计消失，事件保留';
COMMENT ON COLUMN work_item.id             IS '主键';
COMMENT ON COLUMN work_item.project_id     IS '所属项目';
COMMENT ON COLUMN work_item.seq            IS '项目内序号，从 1 递增；并发取号由 project.seq_counter 保证';
COMMENT ON COLUMN work_item.item_key       IS '工作项编号 KEY-序号，如 PAY-123，全局唯一';
COMMENT ON COLUMN work_item.type           IS '类型：REQUIREMENT / BUG / TASK';
COMMENT ON COLUMN work_item.parent_id      IS '父工作项 ID，可空；父子同项目与两层限制由应用校验';
COMMENT ON COLUMN work_item.title          IS '标题，1–256 字符';
COMMENT ON COLUMN work_item.description    IS '描述，Markdown';
COMMENT ON COLUMN work_item.state_id       IS '当前状态 ID';
COMMENT ON COLUMN work_item.priority       IS '优先级：P0 最高 … P3 最低，默认 P2';
COMMENT ON COLUMN work_item.severity       IS '严重程度，仅 BUG 必填：blocker/critical/major/minor';
COMMENT ON COLUMN work_item.assignee_id    IS '负责人，可空；用户删除置 NULL';
COMMENT ON COLUMN work_item.reporter_id    IS '报告人，必填';
COMMENT ON COLUMN work_item.module         IS '模块/组件';
COMMENT ON COLUMN work_item.labels         IS '标签数组 text[]，GIN 索引支持 @> 筛选';
COMMENT ON COLUMN work_item.estimate_hours IS '预估工时 numeric(6,2)，最大 9999.99，NULL 未估';
COMMENT ON COLUMN work_item.start_date     IS '开始日期（date）';
COMMENT ON COLUMN work_item.due_date       IS '截止日期（date）；逾期 = due_date < 今天';
COMMENT ON COLUMN work_item.version        IS '乐观锁版本号，每次更新 +1（应用显式维护，不用触发器）';
COMMENT ON COLUMN work_item.closed_at      IS '进入 done 类别的时间；进入 done 时写、离开 done 时置 NULL（见设计文档 §3.5）';
COMMENT ON COLUMN work_item.created_at     IS '创建时间';
COMMENT ON COLUMN work_item.updated_at     IS '更新时间，默认列表排序依据';
COMMENT ON COLUMN work_item.deleted_at     IS '软删除时间，NULL 未删除；列表与统计一律排除';

-- 3.3 工作项事件  (FR-ITEM-03 / FR-BOARD-01；唯一事实源)
--   注意：本表为不分区形态（架构设计 §8.5：> 500 万行再上分区）。
--   at 用 clock_timestamp() 取微秒精度，避免同毫秒并列导致重建排序不稳。
CREATE TABLE work_item_event (
    id        bigserial    PRIMARY KEY,
    item_id   bigint       NOT NULL,
    field     varchar(32)  NOT NULL,
    old_value text,
    new_value text,
    actor_id  bigint       NOT NULL,
    at        timestamptz  NOT NULL DEFAULT clock_timestamp()
);

COMMENT ON TABLE  work_item_event           IS '工作项事件表（只追加，唯一事实源）；不分区，超过 500 万行再按 at 月分区';
COMMENT ON COLUMN work_item_event.id        IS '主键，单调递增，同微秒事件的稳定排序第二键';
COMMENT ON COLUMN work_item_event.item_id   IS '工作项 ID；无物理外键（分区友好、写入快），完整性由应用保证';
COMMENT ON COLUMN work_item_event.field     IS '变更字段/事件类型：state_id/title/assignee_id/priority/deleted/restored/created 等';
COMMENT ON COLUMN work_item_event.old_value IS '旧值（文本化）；初始状态事件为 NULL';
COMMENT ON COLUMN work_item_event.new_value IS '新值（文本化）';
COMMENT ON COLUMN work_item_event.actor_id  IS '操作人';
COMMENT ON COLUMN work_item_event.at        IS '发生时间，clock_timestamp() 微秒精度';

-- 3.4 评论  (FR-ITEM-06)
CREATE TABLE comment (
    id          bigserial    PRIMARY KEY,
    item_id     bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    author_id   bigint       NOT NULL REFERENCES app_user (id),
    body        text         NOT NULL,
    edited_at   timestamptz,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    deleted_at  timestamptz,
    CONSTRAINT ck_comment_body CHECK (length(btrim(body)) > 0)
);

COMMENT ON TABLE  comment             IS '工作项评论表（FR-ITEM-06）；Markdown，5 分钟内可编辑，软删除';
COMMENT ON COLUMN comment.id          IS '主键';
COMMENT ON COLUMN comment.item_id     IS '所属工作项';
COMMENT ON COLUMN comment.author_id   IS '作者';
COMMENT ON COLUMN comment.body        IS '正文，Markdown';
COMMENT ON COLUMN comment.edited_at   IS '首次编辑时间，非空表示已编辑';
COMMENT ON COLUMN comment.created_at  IS '创建时间';
COMMENT ON COLUMN comment.updated_at  IS '更新时间，触发器维护';
COMMENT ON COLUMN comment.deleted_at  IS '软删除时间';

-- 3.5 外部链接  (P4 预留，本期只建表)
CREATE TABLE external_link (
    id           bigserial     PRIMARY KEY,
    item_id      bigint        NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    system       varchar(24)   NOT NULL,
    link_type    varchar(24)   NOT NULL,
    external_id  varchar(128)  NOT NULL,
    url          varchar(1000) NOT NULL,
    title        varchar(256),
    metadata     jsonb         NOT NULL DEFAULT '{}'::jsonb,
    created_at   timestamptz   NOT NULL DEFAULT now(),
    updated_at   timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT ck_external_link_system CHECK (system IN ('git', 'github', 'gitlab', 'ci', 'im', 'other')),
    CONSTRAINT ck_external_link_type   CHECK (link_type IN ('commit', 'branch', 'pull_request', 'merge_request', 'pipeline', 'issue', 'message', 'other')),
    CONSTRAINT ck_external_link_meta   CHECK (jsonb_typeof(metadata) = 'object')
);

COMMENT ON TABLE  external_link             IS '工作项外部链接表（P4 集成预留，本期只建表不写入）';
COMMENT ON COLUMN external_link.id          IS '主键';
COMMENT ON COLUMN external_link.item_id     IS '所属工作项';
COMMENT ON COLUMN external_link.system      IS '外部系统：git/github/gitlab/ci/im/other';
COMMENT ON COLUMN external_link.link_type   IS '链接类型：commit/branch/pull_request/merge_request/pipeline/issue/message/other';
COMMENT ON COLUMN external_link.external_id IS '外部唯一标识，如 commit SHA、PR 号';
COMMENT ON COLUMN external_link.url         IS '链接';
COMMENT ON COLUMN external_link.title       IS '标题';
COMMENT ON COLUMN external_link.metadata    IS '原始元数据 JSON';
COMMENT ON COLUMN external_link.created_at  IS '创建时间';
COMMENT ON COLUMN external_link.updated_at  IS '更新时间，触发器维护';


-- =============================================================================
-- 4. 统计派生表（V5__stats_tables.sql 建；见该文件）
--    fact_state_interval / stat_daily / stat_rebuild_log / stat_meta
-- =============================================================================


-- =============================================================================
-- 5. 审计
--   架构设计 §5.9：本期不建独立 audit_log，认证/权限类操作写应用日志。
--   本设计不建 audit_log（与架构设计一致）；若合规要求，M3 再加。
-- =============================================================================


-- =============================================================================
-- 6. 通用触发器：维护 updated_at
--   架构设计 §5.3.3 的更新 SQL 已显式写 updated_at = now()；
--   触发器兜底直接 SQL 改动。二者一致，不冲突。
-- =============================================================================
CREATE OR REPLACE FUNCTION trg_set_updated_at()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END;
$$;

COMMENT ON FUNCTION trg_set_updated_at() IS '通用触发器函数：写入前把 updated_at 置为 now()';

CREATE TRIGGER tg_app_user_updated_at        BEFORE UPDATE ON app_user        FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
-- project 的 updated_at 只在业务列变更时刷新；取号 UPDATE seq_counter 不应改变项目排序。
-- 注意：架构设计 §5.6 的取号 SQL 显式 SET updated_at = now()，与这里「不刷新」冲突；
-- 以架构设计为准，取号会刷新 updated_at（见设计文档 §3.4 的取舍说明）。
CREATE TRIGGER tg_project_updated_at         BEFORE UPDATE ON project         FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_workflow_state_updated_at  BEFORE UPDATE ON workflow_state  FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_work_item_updated_at       BEFORE UPDATE ON work_item       FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_comment_updated_at         BEFORE UPDATE ON comment         FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_external_link_updated_at   BEFORE UPDATE ON external_link   FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
CREATE TRIGGER tg_user_preference_updated_at BEFORE UPDATE ON user_preference FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
