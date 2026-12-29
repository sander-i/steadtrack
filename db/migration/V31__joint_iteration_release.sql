-- =============================================================================
-- SteadTrack 项目管理服务 —— 联合迭代发布内核（Joint Iteration Release）
-- 文件: V31__joint_iteration_release.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql、V9__iteration_milestone_worklog.sql、
--       V16__ai_automation.sql、V28__ai_executor_node_platform_config.sql、
--       V30__fix_state_id_events_and_concurrency_defaults.sql
--
-- 设计要点:
--   1. Manifest（不可变清单版本 joint_iteration_revision）是唯一事实源；
--      实体集成分支 integration/<ji_id>/r<rev> 仅作为只读派生产物。
--   2. 严格扁平模型：joint_iteration_member 仅允许引用 work_item，严禁集合嵌套；
--      通过 is_active 局部唯一索引保证同一时刻同一 work_item 仅属一个活跃联合迭代集。
--   3. 明确分离 source_sha（不可变源锚点）、effective_sha（实际采用提交）与
--      resolved_against_hash（依赖基线指纹），彻底防止 DAG 污染与代码偷渡。
--   4. 冻结旧 V26/V29 ai_merge_set* 历史表，不做任何破坏性修改。
-- =============================================================================

-- =============================================================================
-- 1. 项目级发布策略表（project_release_policy）
-- =============================================================================
CREATE TABLE project_release_policy (
    project_id                      bigint       PRIMARY KEY REFERENCES project (id) ON DELETE CASCADE,
    default_base_ref                varchar(255) NOT NULL DEFAULT 'refs/heads/main',
    queue_drift_policy              varchar(32)  NOT NULL DEFAULT 'AUTO_REVERIFY_INHERIT',
    merge_strategy                  varchar(16)  NOT NULL DEFAULT 'NO_FF',
    require_approval_for_low_risk   boolean      NOT NULL DEFAULT false,
    ai_auto_resolve_enabled         boolean      NOT NULL DEFAULT true,
    max_resolve_attempts            integer      NOT NULL DEFAULT 3,
    auto_create_single_item_release boolean      NOT NULL DEFAULT false,
    high_risk_path_patterns         jsonb        NOT NULL DEFAULT '["backend/src/main/resources/db/migration/**","**/security/**","**/auth/**","**/payment/**",".gitlab-ci.yml",".github/workflows/**"]'::jsonb,
    medium_risk_path_patterns       jsonb        NOT NULL DEFAULT '[]'::jsonb,
    preview_strategy                varchar(32)  NOT NULL DEFAULT 'DYNAMIC_PER_REVISION',
    version                         bigint       NOT NULL DEFAULT 0,
    updated_by                      bigint       REFERENCES app_user (id),
    created_at                      timestamptz  NOT NULL DEFAULT now(),
    updated_at                      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_prp_queue_drift_policy CHECK (queue_drift_policy IN ('AUTO_REVERIFY_INHERIT', 'STRICT_REAPPROVE')),
    CONSTRAINT ck_prp_merge_strategy     CHECK (merge_strategy IN ('NO_FF', 'SQUASH')),
    CONSTRAINT ck_prp_resolve_attempts   CHECK (max_resolve_attempts BETWEEN 1 AND 20),
    CONSTRAINT ck_prp_preview_strategy   CHECK (preview_strategy IN ('DYNAMIC_PER_REVISION', 'SHARED_SLOT_LOCK')),
    CONSTRAINT ck_prp_high_risk_patterns CHECK (jsonb_typeof(high_risk_path_patterns) = 'array'),
    CONSTRAINT ck_prp_med_risk_patterns  CHECK (jsonb_typeof(medium_risk_path_patterns) = 'array')
);

COMMENT ON TABLE  project_release_policy                                 IS '项目级联合迭代发布策略配置表（无记录时应用层按默认策略解释）';
COMMENT ON COLUMN project_release_policy.project_id                      IS '所属项目 ID（主键兼外键）';
COMMENT ON COLUMN project_release_policy.default_base_ref                IS '默认目标基线引用（如 refs/heads/main）';
COMMENT ON COLUMN project_release_policy.queue_drift_policy              IS '串行发布队列基线漂移策略：AUTO_REVERIFY_INHERIT（自动重验继承审批）| STRICT_REAPPROVE（严格重批）';
COMMENT ON COLUMN project_release_policy.merge_strategy                  IS '原子合入策略：NO_FF（单 merge commit）| SQUASH（压缩单提交）';
COMMENT ON COLUMN project_release_policy.require_approval_for_low_risk   IS 'LOW 风险等级是否也要求人工冻结审批';
COMMENT ON COLUMN project_release_policy.ai_auto_resolve_enabled         IS '发生冲突时是否允许自动派发 AI 解决冲突';
COMMENT ON COLUMN project_release_policy.max_resolve_attempts            IS '单次冲突允许的最大自动解决尝试次数';
COMMENT ON COLUMN project_release_policy.auto_create_single_item_release IS 'AI 验收通过后是否自动创建单成员联合迭代集推进发布';
COMMENT ON COLUMN project_release_policy.high_risk_path_patterns         IS '确定性高风险路径通配规则数组 JSONB（命中即强制锁定 HIGH 风险）';
COMMENT ON COLUMN project_release_policy.medium_risk_path_patterns       IS '确定性中风险路径通配规则数组 JSONB';
COMMENT ON COLUMN project_release_policy.preview_strategy                IS '预发验证环境隔离策略：DYNAMIC_PER_REVISION | SHARED_SLOT_LOCK';
COMMENT ON COLUMN project_release_policy.version                         IS '乐观锁版本号';
COMMENT ON COLUMN project_release_policy.updated_by                      IS '最后更新人用户 ID';
COMMENT ON COLUMN project_release_policy.created_at                      IS '创建时间';
COMMENT ON COLUMN project_release_policy.updated_at                      IS '更新时间';

-- =============================================================================
-- 2. 待集成交付候选表（delivery_candidate）
-- =============================================================================
CREATE TABLE delivery_candidate (
    id                       bigserial    PRIMARY KEY,
    project_id               bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    work_item_id             bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    producer_type            varchar(16)  NOT NULL,
    producer_ref             varchar(128) NOT NULL,
    source_branch            varchar(255) NOT NULL,
    source_sha               varchar(64)  NOT NULL,
    changed_files            jsonb        NOT NULL DEFAULT '[]'::jsonb,
    acceptance_test_commands jsonb        NOT NULL DEFAULT '[]'::jsonb,
    acceptance_tests_ref     text,
    requirement_spec_ref     text,
    source_updated           boolean      NOT NULL DEFAULT false,
    status                   varchar(24)  NOT NULL DEFAULT 'AVAILABLE',
    registered_by            bigint       REFERENCES app_user (id),
    created_at               timestamptz  NOT NULL DEFAULT now(),
    updated_at               timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_dc_producer_type CHECK (producer_type IN ('AI', 'HUMAN')),
    CONSTRAINT ck_dc_status        CHECK (status IN ('AVAILABLE', 'IN_RELEASE', 'RELEASED', 'ARCHIVED')),
    CONSTRAINT ck_dc_changed_files CHECK (jsonb_typeof(changed_files) = 'array'),
    CONSTRAINT ck_dc_test_cmds     CHECK (jsonb_typeof(acceptance_test_commands) = 'array'),
    CONSTRAINT uk_dc_work_item     UNIQUE (work_item_id)
);

COMMENT ON TABLE  delivery_candidate                          IS '待集成交付单元候选池：接收 AI ACCEPTANCE 完成或人工登记的干净交付快照';
COMMENT ON COLUMN delivery_candidate.id                       IS '主键';
COMMENT ON COLUMN delivery_candidate.project_id               IS '所属项目 ID';
COMMENT ON COLUMN delivery_candidate.work_item_id             IS '对应工作项 ID（每个工作项保留最新候选快照）';
COMMENT ON COLUMN delivery_candidate.producer_type            IS '交付生产者类型：AI | HUMAN';
COMMENT ON COLUMN delivery_candidate.producer_ref             IS '生产者关联引用（如 job:881 或 user:12）';
COMMENT ON COLUMN delivery_candidate.source_branch            IS '源开发分支（如 agent/STEADTRACK-43 或 feat/STEADTRACK-44）';
COMMENT ON COLUMN delivery_candidate.source_sha               IS '最新验收通过的源分支 40 位提交 SHA';
COMMENT ON COLUMN delivery_candidate.changed_files            IS '规范化变更文件路径数组 JSONB';
COMMENT ON COLUMN delivery_candidate.acceptance_test_commands IS '可复放验收测试命令清单 JSONB';
COMMENT ON COLUMN delivery_candidate.acceptance_tests_ref     IS '验收标准与测试结果引用摘要';
COMMENT ON COLUMN delivery_candidate.requirement_spec_ref     IS '需求规格/工作项描述引用';
COMMENT ON COLUMN delivery_candidate.source_updated           IS '入集后源分支是否出现了比已纳入清单更新的提交';
COMMENT ON COLUMN delivery_candidate.status                   IS '候选状态：AVAILABLE（待集成）/ IN_RELEASE（已在活跃集）/ RELEASED（已发布）/ ARCHIVED（已归档）';
COMMENT ON COLUMN delivery_candidate.registered_by            IS '登记人用户 ID';
COMMENT ON COLUMN delivery_candidate.created_at               IS '创建时间';
COMMENT ON COLUMN delivery_candidate.updated_at               IS '更新时间';

CREATE INDEX idx_dc_project_status ON delivery_candidate (project_id, status, updated_at DESC);

-- =============================================================================
-- 3. 联合迭代集主表（joint_iteration）
-- =============================================================================
CREATE TABLE joint_iteration (
    id                  bigserial    PRIMARY KEY,
    project_id          bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    iteration_id        bigint       REFERENCES iteration (id) ON DELETE SET NULL,
    title               varchar(256) NOT NULL,
    description         text,
    base_ref            varchar(255) NOT NULL,
    status              varchar(24)  NOT NULL DEFAULT 'DRAFT',
    current_revision    integer      NOT NULL DEFAULT 1,
    frozen_revision     integer,
    queue_position      integer,
    enqueued_at         timestamptz,
    release_snapshot_id bigint,
    idempotency_key     varchar(128),
    version             bigint       NOT NULL DEFAULT 0,
    created_by          bigint       REFERENCES app_user (id),
    updated_by          bigint       REFERENCES app_user (id),
    created_at          timestamptz  NOT NULL DEFAULT now(),
    updated_at          timestamptz  NOT NULL DEFAULT now(),
    published_at        timestamptz,
    rolled_back_at      timestamptz,
    canceled_at         timestamptz,
    CONSTRAINT ck_ji_status           CHECK (status IN ('DRAFT', 'ACTIVE', 'FROZEN', 'QUEUED', 'PUBLISHING', 'PUBLISHED', 'ROLLED_BACK', 'CANCELED')),
    CONSTRAINT ck_ji_title            CHECK (length(btrim(title)) BETWEEN 1 AND 256),
    CONSTRAINT ck_ji_current_revision CHECK (current_revision >= 1),
    CONSTRAINT ck_ji_frozen_revision  CHECK (frozen_revision IS NULL OR frozen_revision >= 1),
    CONSTRAINT ck_ji_queue_position   CHECK (queue_position IS NULL OR queue_position >= 1)
);

COMMENT ON TABLE  joint_iteration                     IS '联合迭代集容器表：面向目标基线分支的多需求联合验证、串行发布与整体回滚编排单元';
COMMENT ON COLUMN joint_iteration.id                  IS '主键（对外展示编号为 JI-<id>）';
COMMENT ON COLUMN joint_iteration.project_id          IS '所属项目 ID';
COMMENT ON COLUMN joint_iteration.iteration_id        IS '可选关联的项目迭代 ID';
COMMENT ON COLUMN joint_iteration.title               IS '联合迭代集标题';
COMMENT ON COLUMN joint_iteration.description         IS '联合迭代集说明';
COMMENT ON COLUMN joint_iteration.base_ref            IS '目标基线分支引用（如 refs/heads/main）';
COMMENT ON COLUMN joint_iteration.status              IS '容器状态：DRAFT/ACTIVE/FROZEN/QUEUED/PUBLISHING/PUBLISHED/ROLLED_BACK/CANCELED';
COMMENT ON COLUMN joint_iteration.current_revision    IS '当前最新清单版本号（从 1 递增）';
COMMENT ON COLUMN joint_iteration.frozen_revision     IS '已审批冻结的清单版本号';
COMMENT ON COLUMN joint_iteration.queue_position      IS '在串行发布队列中的位置（QUEUED 时非空）';
COMMENT ON COLUMN joint_iteration.enqueued_at         IS '进入发布队列时间（FIFO 排序依据）';
COMMENT ON COLUMN joint_iteration.release_snapshot_id IS '发布成功后的不可变发布快照 ID';
COMMENT ON COLUMN joint_iteration.idempotency_key     IS '创建请求幂等键';
COMMENT ON COLUMN joint_iteration.version             IS '乐观锁版本号';
COMMENT ON COLUMN joint_iteration.created_by          IS '创建人用户 ID';
COMMENT ON COLUMN joint_iteration.updated_by          IS '最后更新人用户 ID';
COMMENT ON COLUMN joint_iteration.created_at          IS '创建时间';
COMMENT ON COLUMN joint_iteration.updated_at          IS '更新时间';
COMMENT ON COLUMN joint_iteration.published_at        IS '原子发布成功时间';
COMMENT ON COLUMN joint_iteration.rolled_back_at      IS '整体回滚完成时间';
COMMENT ON COLUMN joint_iteration.canceled_at         IS '取消时间';

CREATE INDEX idx_ji_project_status ON joint_iteration (project_id, status, id DESC);
CREATE INDEX idx_ji_iteration      ON joint_iteration (iteration_id) WHERE iteration_id IS NOT NULL;
CREATE INDEX idx_ji_queue          ON joint_iteration (project_id, base_ref, status, queue_position, enqueued_at)
    WHERE status IN ('FROZEN', 'QUEUED', 'PUBLISHING');
-- 同一项目同一目标基线同一时刻最多允许一个正在发布的联合迭代集
CREATE UNIQUE INDEX uk_ji_publishing_per_branch
    ON joint_iteration (project_id, base_ref)
    WHERE status = 'PUBLISHING';
CREATE UNIQUE INDEX uk_ji_idempotency
    ON joint_iteration (project_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

-- =============================================================================
-- 4. 清单版本不可变快照表（joint_iteration_revision）
-- =============================================================================
CREATE TABLE joint_iteration_revision (
    id                      bigserial    PRIMARY KEY,
    joint_iteration_id      bigint       NOT NULL REFERENCES joint_iteration (id) ON DELETE CASCADE,
    revision                integer      NOT NULL,
    status                  varchar(24)  NOT NULL DEFAULT 'CREATED',
    base_ref                varchar(255) NOT NULL,
    base_sha                varchar(64)  NOT NULL,
    manifest_json           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    manifest_hash           varchar(128) NOT NULL,
    integration_branch      varchar(255),
    integration_head_sha    varchar(64),
    verified_tree_sha       varchar(64),
    mr_iid                  bigint,
    mr_url                  text,
    rule_risk_level              varchar(16)  NOT NULL DEFAULT 'LOW',
    suggested_risk_level         varchar(16),
    inherited_baseline_risk_level varchar(16),
    risk_level                   varchar(16)  NOT NULL DEFAULT 'LOW',
    requires_human_approval boolean      NOT NULL DEFAULT false,
    precheck_report         jsonb        NOT NULL DEFAULT '{}'::jsonb,
    validation_report       jsonb        NOT NULL DEFAULT '{}'::jsonb,
    artifact_ref            varchar(512),
    preview_url             varchar(1000),
    approved_by             bigint       REFERENCES app_user (id),
    approved_at             timestamptz,
    approval_note           text,
    failure_reason          text,
    superseded_by_revision  integer,
    created_by              bigint       REFERENCES app_user (id),
    created_at              timestamptz  NOT NULL DEFAULT now(),
    updated_at              timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_jir_revision_num    CHECK (revision >= 1),
    CONSTRAINT ck_jir_status          CHECK (status IN (
        'CREATED', 'PRECHECKING', 'CONFLICT', 'RESOLVING', 'BUILDING',
        'VALIDATING', 'VALIDATION_FAILED', 'READY', 'FROZEN', 'PUBLISHED', 'SUPERSEDED'
    )),
    CONSTRAINT ck_jir_rule_risk       CHECK (rule_risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jir_suggested_risk  CHECK (suggested_risk_level IS NULL OR suggested_risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jir_inherited_risk  CHECK (inherited_baseline_risk_level IS NULL OR inherited_baseline_risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jir_risk_level      CHECK (risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jir_manifest_json   CHECK (jsonb_typeof(manifest_json) = 'object'),
    CONSTRAINT ck_jir_precheck_json   CHECK (jsonb_typeof(precheck_report) = 'object'),
    CONSTRAINT ck_jir_validation_json CHECK (jsonb_typeof(validation_report) = 'object'),
    CONSTRAINT uk_ji_revision         UNIQUE (joint_iteration_id, revision)
);

COMMENT ON TABLE  joint_iteration_revision                         IS '不可变 Manifest 清单版本表：集成分支仅由本快照确定性派生，任何成员/基线/解决变更均生成新版本';
COMMENT ON COLUMN joint_iteration_revision.id                      IS '主键';
COMMENT ON COLUMN joint_iteration_revision.joint_iteration_id      IS '所属联合迭代集 ID';
COMMENT ON COLUMN joint_iteration_revision.revision                IS '版本号（同一集合内从 1 递增）';
COMMENT ON COLUMN joint_iteration_revision.status                  IS '版本状态：CREATED/PRECHECKING/CONFLICT/RESOLVING/BUILDING/VALIDATING/VALIDATION_FAILED/READY/FROZEN/PUBLISHED/SUPERSEDED';
COMMENT ON COLUMN joint_iteration_revision.base_ref                IS '不可变目标基线引用';
COMMENT ON COLUMN joint_iteration_revision.base_sha                IS '不可变目标基线提交 SHA';
COMMENT ON COLUMN joint_iteration_revision.manifest_json           IS '完整不可变 Manifest 快照 JSON';
COMMENT ON COLUMN joint_iteration_revision.manifest_hash           IS '由 (base_ref, base_sha, ordered[(work_item_id, source_sha, effective_sha)]) 计算的 SHA-256 指纹';
COMMENT ON COLUMN joint_iteration_revision.integration_branch      IS '只读实体集成分支：integration/<ji_id>/r<rev>';
COMMENT ON COLUMN joint_iteration_revision.integration_head_sha    IS '集成分支最新只读 HEAD 提交 SHA';
COMMENT ON COLUMN joint_iteration_revision.verified_tree_sha       IS '通过验证的集成分支树对象哈希，发布时强制断言一致';
COMMENT ON COLUMN joint_iteration_revision.mr_iid                  IS 'GitLab 自动创建的合并请求 IID';
COMMENT ON COLUMN joint_iteration_revision.mr_url                  IS 'GitLab 自动创建的合并请求链接';
COMMENT ON COLUMN joint_iteration_revision.rule_risk_level               IS '编排器确定性规则引擎判定的风险下界：LOW/MEDIUM/HIGH';
COMMENT ON COLUMN joint_iteration_revision.suggested_risk_level          IS '执行器/解决者建议风险等级（只能提级，严禁降级）';
COMMENT ON COLUMN joint_iteration_revision.inherited_baseline_risk_level IS '队列基线漂移自动重验继承模式保存的原冻结版本基线风险等级，防止与建议风险混用被覆写';
COMMENT ON COLUMN joint_iteration_revision.risk_level                    IS '最终生效风险等级：max(rule_risk_level, suggested_risk_level)';
COMMENT ON COLUMN joint_iteration_revision.requires_human_approval IS '是否强制需要人工冻结审批';
COMMENT ON COLUMN joint_iteration_revision.precheck_report         IS 'L1/L2 分层预检报告 JSON';
COMMENT ON COLUMN joint_iteration_revision.validation_report       IS 'CI 与验收测试验证报告 JSON';
COMMENT ON COLUMN joint_iteration_revision.artifact_ref            IS '一次构建生成的不可变制品标签/镜像引用';
COMMENT ON COLUMN joint_iteration_revision.preview_url             IS '动态预览或预发环境地址';
COMMENT ON COLUMN joint_iteration_revision.approved_by             IS '冻结审批人用户 ID';
COMMENT ON COLUMN joint_iteration_revision.approved_at             IS '冻结审批时间';
COMMENT ON COLUMN joint_iteration_revision.approval_note           IS '冻结审批备注';
COMMENT ON COLUMN joint_iteration_revision.failure_reason          IS '失败或验证未通过原因';
COMMENT ON COLUMN joint_iteration_revision.superseded_by_revision  IS '被哪个新版本号取代（SUPERSEDED 时填写）';
COMMENT ON COLUMN joint_iteration_revision.created_by              IS '创建人用户 ID';
COMMENT ON COLUMN joint_iteration_revision.created_at              IS '创建时间';
COMMENT ON COLUMN joint_iteration_revision.updated_at              IS '更新时间';

CREATE INDEX idx_jir_ji_status ON joint_iteration_revision (joint_iteration_id, status);

-- =============================================================================
-- 5. 联合迭代集扁平成员表（joint_iteration_member）
-- =============================================================================
CREATE TABLE joint_iteration_member (
    id                       bigserial    PRIMARY KEY,
    joint_iteration_id       bigint       NOT NULL REFERENCES joint_iteration (id) ON DELETE CASCADE,
    revision_id              bigint       NOT NULL REFERENCES joint_iteration_revision (id) ON DELETE CASCADE,
    work_item_id             bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    item_key                 varchar(24)  NOT NULL,
    producer_type            varchar(16)  NOT NULL,
    producer_ref             varchar(128) NOT NULL,
    merge_order              integer      NOT NULL,
    source_branch            varchar(255) NOT NULL,
    source_sha               varchar(64)  NOT NULL,
    effective_sha            varchar(64)  NOT NULL,
    latest_source_sha        varchar(64),
    source_updated           boolean      NOT NULL DEFAULT false,
    resolution_id            bigint,
    resolution_branch        varchar(255),
    resolved_against_hash    varchar(128),
    member_status            varchar(24)  NOT NULL DEFAULT 'PENDING',
    conflict_files           jsonb        NOT NULL DEFAULT '[]'::jsonb,
    changed_files            jsonb        NOT NULL DEFAULT '[]'::jsonb,
    acceptance_test_commands jsonb        NOT NULL DEFAULT '[]'::jsonb,
    is_active                boolean      NOT NULL DEFAULT true,
    created_at               timestamptz  NOT NULL DEFAULT now(),
    updated_at               timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_jim_producer_type CHECK (producer_type IN ('AI', 'HUMAN')),
    CONSTRAINT ck_jim_merge_order   CHECK (merge_order >= 1),
    CONSTRAINT ck_jim_member_status CHECK (member_status IN (
        'PENDING', 'PRECHECK_OK', 'CONFLICT', 'RESOLVING', 'RESOLVED', 'INVALIDATED', 'SOURCE_UPDATED'
    )),
    CONSTRAINT ck_jim_conflict_files CHECK (jsonb_typeof(conflict_files) = 'array'),
    CONSTRAINT ck_jim_changed_files  CHECK (jsonb_typeof(changed_files) = 'array'),
    CONSTRAINT ck_jim_test_cmds      CHECK (jsonb_typeof(acceptance_test_commands) = 'array'),
    CONSTRAINT uk_jim_rev_order      UNIQUE (revision_id, merge_order),
    CONSTRAINT uk_jim_rev_work_item  UNIQUE (revision_id, work_item_id)
);

-- 排他所有权：任意时刻一个工作项最多只能属于一个活跃联合迭代集的当前版本（彻底防并发双入集）
CREATE UNIQUE INDEX uk_ji_member_active_work_item
    ON joint_iteration_member (work_item_id)
    WHERE is_active = true;

CREATE INDEX idx_jim_ji_rev   ON joint_iteration_member (joint_iteration_id, revision_id, merge_order);
CREATE INDEX idx_jim_item     ON joint_iteration_member (work_item_id);

COMMENT ON TABLE  joint_iteration_member                          IS '联合迭代集扁平成员表：仅允许引用 work_item（严禁 SET 嵌套），分离 source_sha/effective_sha/resolved_against_hash';
COMMENT ON COLUMN joint_iteration_member.id                       IS '主键';
COMMENT ON COLUMN joint_iteration_member.joint_iteration_id       IS '所属联合迭代集 ID';
COMMENT ON COLUMN joint_iteration_member.revision_id              IS '所属清单版本 ID';
COMMENT ON COLUMN joint_iteration_member.work_item_id             IS '成员工作项 ID（严格扁平，禁止 SET 嵌套）';
COMMENT ON COLUMN joint_iteration_member.item_key                 IS '工作项编号快照（如 STEADTRACK-43）';
COMMENT ON COLUMN joint_iteration_member.producer_type            IS '交付生产者类型：AI | HUMAN';
COMMENT ON COLUMN joint_iteration_member.producer_ref             IS '生产者引用（如 job:881 或 user:12）';
COMMENT ON COLUMN joint_iteration_member.merge_order              IS '在当前清单版本中的累加合并顺序（从 1 递增）';
COMMENT ON COLUMN joint_iteration_member.source_branch            IS '源分支名称（冲突解决期间绝不污染源分支）';
COMMENT ON COLUMN joint_iteration_member.source_sha               IS '不可变源锚点 SHA（该任务验收通过时的干净提交）';
COMMENT ON COLUMN joint_iteration_member.effective_sha            IS '实际采用提交 SHA（无冲突时等于 source_sha；冲突解决后为 resolved_commit_sha；依赖失效时重置回 source_sha）';
COMMENT ON COLUMN joint_iteration_member.latest_source_sha        IS '检测到的源分支最新提交 SHA（非空且不等于 source_sha 时提示同步）';
COMMENT ON COLUMN joint_iteration_member.source_updated           IS '源分支是否存在更新提交待显式同步';
COMMENT ON COLUMN joint_iteration_member.resolution_id            IS '关联的冲突解决记录 ID（joint_iteration_conflict_resolution.id）';
COMMENT ON COLUMN joint_iteration_member.resolution_branch        IS '临时冲突解决分支名（resolve/<ji_id>/<item_key>/r<rev>）';
COMMENT ON COLUMN joint_iteration_member.resolved_against_hash    IS '冲突解决依赖指纹 SHA256(base_sha || P_k)；前序成员或基线变化不匹配时强制失效回退';
COMMENT ON COLUMN joint_iteration_member.member_status            IS '成员状态：PENDING/PRECHECK_OK/CONFLICT/RESOLVING/RESOLVED/INVALIDATED/SOURCE_UPDATED';
COMMENT ON COLUMN joint_iteration_member.conflict_files           IS 'L1 预检命中的冲突文件路径数组 JSONB';
COMMENT ON COLUMN joint_iteration_member.changed_files            IS '成员变更文件路径数组 JSONB';
COMMENT ON COLUMN joint_iteration_member.acceptance_test_commands IS '成员验收测试命令清单 JSONB';
COMMENT ON COLUMN joint_iteration_member.is_active                IS '是否仍持有活跃排他所有权（版本被取代或集合进入终态时置 false）';
COMMENT ON COLUMN joint_iteration_member.created_at               IS '创建时间';
COMMENT ON COLUMN joint_iteration_member.updated_at               IS '更新时间';

-- =============================================================================
-- 6. 冲突解决与高风险审批审计表（joint_iteration_conflict_resolution）
-- =============================================================================
CREATE TABLE joint_iteration_conflict_resolution (
    id                        bigserial    PRIMARY KEY,
    resolution_key            varchar(64)  NOT NULL,
    joint_iteration_id        bigint       NOT NULL REFERENCES joint_iteration (id) ON DELETE CASCADE,
    revision_id               bigint       NOT NULL REFERENCES joint_iteration_revision (id) ON DELETE CASCADE,
    revision                  integer      NOT NULL,
    member_id                 bigint       NOT NULL REFERENCES joint_iteration_member (id) ON DELETE CASCADE,
    member_work_item_id       bigint       NOT NULL REFERENCES work_item (id) ON DELETE CASCADE,
    conflict_with_item_ids    jsonb        NOT NULL DEFAULT '[]'::jsonb,
    resolution_branch         varchar(255) NOT NULL,
    base_sha                  varchar(64)  NOT NULL,
    source_sha                varchar(64)  NOT NULL,
    resolved_commit_sha       varchar(64),
    resolved_against_hash     varchar(128) NOT NULL,
    conflict_files            jsonb        NOT NULL DEFAULT '[]'::jsonb,
    resolver_type             varchar(16)  NOT NULL,
    resolver_run_ref          varchar(128),
    decision_summary          text,
    impact_analysis           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    test_results              jsonb        NOT NULL DEFAULT '{}'::jsonb,
    rule_risk_level           varchar(16)  NOT NULL DEFAULT 'MEDIUM',
    ai_suggested_risk_level   varchar(16),
    final_risk_level          varchar(16)  NOT NULL DEFAULT 'MEDIUM',
    approval_status           varchar(24)  NOT NULL DEFAULT 'PENDING',
    approved_by               bigint       REFERENCES app_user (id),
    approved_at               timestamptz,
    approval_note             text,
    created_at                timestamptz  NOT NULL DEFAULT now(),
    updated_at                timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_jicr_resolver_type      CHECK (resolver_type IN ('AI', 'HUMAN')),
    CONSTRAINT ck_jicr_rule_risk          CHECK (rule_risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jicr_ai_risk            CHECK (ai_suggested_risk_level IS NULL OR ai_suggested_risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jicr_final_risk         CHECK (final_risk_level IN ('LOW', 'MEDIUM', 'HIGH')),
    CONSTRAINT ck_jicr_approval_status    CHECK (approval_status IN ('NOT_REQUIRED', 'PENDING', 'APPROVED', 'REJECTED', 'INVALIDATED')),
    CONSTRAINT ck_jicr_conflict_items     CHECK (jsonb_typeof(conflict_with_item_ids) = 'array'),
    CONSTRAINT ck_jicr_conflict_files     CHECK (jsonb_typeof(conflict_files) = 'array'),
    CONSTRAINT ck_jicr_impact_json        CHECK (jsonb_typeof(impact_analysis) = 'object'),
    CONSTRAINT ck_jicr_test_results_json  CHECK (jsonb_typeof(test_results) = 'object'),
    CONSTRAINT uk_jicr_resolution_key     UNIQUE (resolution_key)
);

ALTER TABLE joint_iteration_member
    ADD CONSTRAINT fk_jim_resolution
        FOREIGN KEY (resolution_id) REFERENCES joint_iteration_conflict_resolution (id) ON DELETE SET NULL;

CREATE INDEX idx_jicr_ji_rev       ON joint_iteration_conflict_resolution (joint_iteration_id, revision_id);
CREATE INDEX idx_jicr_member_item  ON joint_iteration_conflict_resolution (member_work_item_id);
CREATE INDEX idx_jicr_approval     ON joint_iteration_conflict_resolution (joint_iteration_id, approval_status);

COMMENT ON TABLE  joint_iteration_conflict_resolution                         IS '冲突解决与高风险复核审计表：记录独立解决分支、决策摘要、双方测试验证与不可降级风险审批';
COMMENT ON COLUMN joint_iteration_conflict_resolution.id                      IS '主键';
COMMENT ON COLUMN joint_iteration_conflict_resolution.resolution_key          IS '业务唯一标识（如 res_<ji>_<rev>_<seq>）';
COMMENT ON COLUMN joint_iteration_conflict_resolution.joint_iteration_id      IS '所属联合迭代集 ID';
COMMENT ON COLUMN joint_iteration_conflict_resolution.revision_id             IS '触发解决的清单版本 ID';
COMMENT ON COLUMN joint_iteration_conflict_resolution.revision                IS '版本号快照';
COMMENT ON COLUMN joint_iteration_conflict_resolution.member_id               IS '冲突成员行 ID';
COMMENT ON COLUMN joint_iteration_conflict_resolution.member_work_item_id     IS '冲突成员工作项 ID';
COMMENT ON COLUMN joint_iteration_conflict_resolution.conflict_with_item_ids  IS '与其产生冲突的前序工作项 ID 列表 JSONB';
COMMENT ON COLUMN joint_iteration_conflict_resolution.resolution_branch       IS '独立临时冲突解决分支名';
COMMENT ON COLUMN joint_iteration_conflict_resolution.base_sha                IS '解决时所依据的基线提交 SHA';
COMMENT ON COLUMN joint_iteration_conflict_resolution.source_sha              IS '派生解决分支的干净源提交 SHA';
COMMENT ON COLUMN joint_iteration_conflict_resolution.resolved_commit_sha     IS '解决完成并跑通双方测试后的提交 SHA';
COMMENT ON COLUMN joint_iteration_conflict_resolution.resolved_against_hash   IS '依赖指纹 SHA256(base_sha || P_k)';
COMMENT ON COLUMN joint_iteration_conflict_resolution.conflict_files          IS '冲突文件列表 JSONB';
COMMENT ON COLUMN joint_iteration_conflict_resolution.resolver_type           IS '解决者类型：AI | HUMAN';
COMMENT ON COLUMN joint_iteration_conflict_resolution.resolver_run_ref        IS '执行器运行引用或登记人引用';
COMMENT ON COLUMN joint_iteration_conflict_resolution.decision_summary        IS '冲突解决决策摘要';
COMMENT ON COLUMN joint_iteration_conflict_resolution.impact_analysis         IS '影响范围分析 JSONB';
COMMENT ON COLUMN joint_iteration_conflict_resolution.test_results            IS '双方验收测试执行结果 JSONB';
COMMENT ON COLUMN joint_iteration_conflict_resolution.rule_risk_level         IS '规则引擎判定的风险下界：LOW/MEDIUM/HIGH';
COMMENT ON COLUMN joint_iteration_conflict_resolution.ai_suggested_risk_level IS 'AI 建议风险等级（只能上调不可降级）';
COMMENT ON COLUMN joint_iteration_conflict_resolution.final_risk_level        IS '最终风险等级：max(rule_risk_level, ai_suggested_risk_level)';
COMMENT ON COLUMN joint_iteration_conflict_resolution.approval_status         IS '审批状态：NOT_REQUIRED/PENDING/APPROVED/REJECTED/INVALIDATED';
COMMENT ON COLUMN joint_iteration_conflict_resolution.approved_by             IS '审批人用户 ID';
COMMENT ON COLUMN joint_iteration_conflict_resolution.approved_at             IS '审批时间';
COMMENT ON COLUMN joint_iteration_conflict_resolution.approval_note           IS '审批意见';
COMMENT ON COLUMN joint_iteration_conflict_resolution.created_at              IS '创建时间';
COMMENT ON COLUMN joint_iteration_conflict_resolution.updated_at              IS '更新时间';

-- =============================================================================
-- 7. 不可变发布快照表（joint_iteration_release_snapshot）
-- =============================================================================
CREATE TABLE joint_iteration_release_snapshot (
    id                           bigserial    PRIMARY KEY,
    joint_iteration_id           bigint       NOT NULL REFERENCES joint_iteration (id) ON DELETE CASCADE,
    revision_id                  bigint       NOT NULL REFERENCES joint_iteration_revision (id),
    frozen_revision              integer      NOT NULL,
    project_id                   bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    base_ref                     varchar(255) NOT NULL,
    base_sha_before_release      varchar(64)  NOT NULL,
    manifest_hash                varchar(128) NOT NULL,
    release_commit_sha           varchar(64)  NOT NULL,
    verified_tree_sha            varchar(64)  NOT NULL,
    release_tag                  varchar(255) NOT NULL,
    release_artifact_ref         varchar(512),
    previous_release_snapshot_id bigint       REFERENCES joint_iteration_release_snapshot (id),
    rollback_mode                varchar(32)  NOT NULL DEFAULT 'STANDARD_REVERT',
    rolled_back                  boolean      NOT NULL DEFAULT false,
    rollback_commit_sha          varchar(64),
    rollback_tag                 varchar(255),
    rollback_artifact_ref        varchar(512),
    rollback_reason              text,
    rolled_back_by               bigint       REFERENCES app_user (id),
    rolled_back_at               timestamptz,
    published_by                 bigint       REFERENCES app_user (id),
    published_at                 timestamptz  NOT NULL DEFAULT now(),
    created_at                   timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_jirs_rollback_mode CHECK (rollback_mode IN ('STANDARD_REVERT', 'FORWARD_FIX_ONLY')),
    CONSTRAINT uk_jirs_ji            UNIQUE (joint_iteration_id),
    CONSTRAINT uk_jirs_tag           UNIQUE (project_id, release_tag)
);

ALTER TABLE joint_iteration
    ADD CONSTRAINT fk_ji_release_snapshot
        FOREIGN KEY (release_snapshot_id) REFERENCES joint_iteration_release_snapshot (id) ON DELETE SET NULL;

CREATE INDEX idx_jirs_project_time ON joint_iteration_release_snapshot (project_id, base_ref, published_at DESC);

COMMENT ON TABLE  joint_iteration_release_snapshot                              IS '不可变发布快照表：记录原子合入提交、树哈希断言、制品晋升引用与整体回滚关联';
COMMENT ON COLUMN joint_iteration_release_snapshot.id                           IS '主键';
COMMENT ON COLUMN joint_iteration_release_snapshot.joint_iteration_id           IS '所属联合迭代集 ID';
COMMENT ON COLUMN joint_iteration_release_snapshot.revision_id                  IS '已发布的清单版本 ID';
COMMENT ON COLUMN joint_iteration_release_snapshot.frozen_revision              IS '已发布的冻结版本号';
COMMENT ON COLUMN joint_iteration_release_snapshot.project_id                   IS '所属项目 ID';
COMMENT ON COLUMN joint_iteration_release_snapshot.base_ref                     IS '发布目标基线分支';
COMMENT ON COLUMN joint_iteration_release_snapshot.base_sha_before_release      IS '发布原子合并前基线分支 HEAD SHA';
COMMENT ON COLUMN joint_iteration_release_snapshot.manifest_hash                IS '已发布清单 SHA-256 哈希';
COMMENT ON COLUMN joint_iteration_release_snapshot.release_commit_sha           IS '合入基线产生的单一原子发布提交 SHA';
COMMENT ON COLUMN joint_iteration_release_snapshot.verified_tree_sha            IS '发布前断言一致的树对象 SHA';
COMMENT ON COLUMN joint_iteration_release_snapshot.release_tag                  IS '不可变发布标签（如 release/JI-12-r3）';
COMMENT ON COLUMN joint_iteration_release_snapshot.release_artifact_ref         IS '生产晋升的不可变制品引用';
COMMENT ON COLUMN joint_iteration_release_snapshot.previous_release_snapshot_id IS '上一稳定发布快照 ID（用于快速制品回切）';
COMMENT ON COLUMN joint_iteration_release_snapshot.rollback_mode                IS '回滚模式：STANDARD_REVERT（标准代码与制品回滚）| FORWARD_FIX_ONLY（含不可逆 DDL 仅允许向前修复）';
COMMENT ON COLUMN joint_iteration_release_snapshot.rolled_back                  IS '是否已执行整体回滚';
COMMENT ON COLUMN joint_iteration_release_snapshot.rollback_commit_sha          IS '整体代码回滚产生的 revert 提交 SHA';
COMMENT ON COLUMN joint_iteration_release_snapshot.rollback_tag                 IS '回滚标签（如 rollback/JI-12）';
COMMENT ON COLUMN joint_iteration_release_snapshot.rollback_artifact_ref        IS '回滚后恢复的稳定制品引用';
COMMENT ON COLUMN joint_iteration_release_snapshot.rollback_reason              IS '回滚原因';
COMMENT ON COLUMN joint_iteration_release_snapshot.rolled_back_by               IS '触发回滚的用户 ID';
COMMENT ON COLUMN joint_iteration_release_snapshot.rolled_back_at               IS '回滚完成时间';
COMMENT ON COLUMN joint_iteration_release_snapshot.published_by                 IS '发布执行人/审批人用户 ID';
COMMENT ON COLUMN joint_iteration_release_snapshot.published_at                 IS '发布完成时间';
COMMENT ON COLUMN joint_iteration_release_snapshot.created_at                   IS '创建时间';

-- =============================================================================
-- 8. 原子执行器运行队列表（joint_iteration_run）
-- =============================================================================
CREATE TABLE joint_iteration_run (
    id                 bigserial    PRIMARY KEY,
    joint_iteration_id bigint       NOT NULL REFERENCES joint_iteration (id) ON DELETE CASCADE,
    revision_id        bigint       NOT NULL REFERENCES joint_iteration_revision (id) ON DELETE CASCADE,
    revision           integer      NOT NULL,
    project_id         bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    run_type           varchar(32)  NOT NULL,
    status             varchar(24)  NOT NULL DEFAULT 'QUEUED',
    attempt            integer      NOT NULL DEFAULT 1,
    payload            jsonb        NOT NULL DEFAULT '{}'::jsonb,
    result             jsonb        NOT NULL DEFAULT '{}'::jsonb,
    error_code         varchar(48),
    error_message      text,
    lease_owner        varchar(128),
    lease_expires_at   timestamptz,
    heartbeat_at       timestamptz,
    cancel_requested   boolean      NOT NULL DEFAULT false,
    idempotency_key    varchar(128),
    created_by         bigint       REFERENCES app_user (id),
    created_at         timestamptz  NOT NULL DEFAULT now(),
    updated_at         timestamptz  NOT NULL DEFAULT now(),
    started_at         timestamptz,
    finished_at        timestamptz,
    CONSTRAINT ck_jirun_type        CHECK (run_type IN (
        'RELEASE_PRECHECK', 'RELEASE_RESOLVE', 'RELEASE_BUILD_VERIFY', 'RELEASE_PUBLISH', 'RELEASE_ROLLBACK'
    )),
    CONSTRAINT ck_jirun_status      CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED')),
    CONSTRAINT ck_jirun_attempt     CHECK (attempt >= 1),
    CONSTRAINT ck_jirun_payload     CHECK (jsonb_typeof(payload) = 'object'),
    CONSTRAINT ck_jirun_result      CHECK (jsonb_typeof(result) = 'object')
);

CREATE INDEX idx_jirun_status_created ON joint_iteration_run (status, created_at);
CREATE INDEX idx_jirun_ji_rev         ON joint_iteration_run (joint_iteration_id, revision_id, run_type);
CREATE INDEX idx_jirun_lease_expires  ON joint_iteration_run (status, lease_expires_at) WHERE status = 'RUNNING';
CREATE UNIQUE INDEX uk_jirun_idempotency
    ON joint_iteration_run (idempotency_key)
    WHERE idempotency_key IS NOT NULL AND status IN ('QUEUED', 'RUNNING');

COMMENT ON TABLE  joint_iteration_run                    IS '联合迭代发布原子运行队列：承载 5 类无状态执行器作业（PRECHECK/RESOLVE/BUILD_VERIFY/PUBLISH/ROLLBACK）';
COMMENT ON COLUMN joint_iteration_run.id                 IS '主键';
COMMENT ON COLUMN joint_iteration_run.joint_iteration_id IS '所属联合迭代集 ID';
COMMENT ON COLUMN joint_iteration_run.revision_id        IS '目标清单版本 ID';
COMMENT ON COLUMN joint_iteration_run.revision           IS '目标清单版本号';
COMMENT ON COLUMN joint_iteration_run.project_id         IS '所属项目 ID';
COMMENT ON COLUMN joint_iteration_run.run_type           IS '原子作业类型：RELEASE_PRECHECK/RELEASE_RESOLVE/RELEASE_BUILD_VERIFY/RELEASE_PUBLISH/RELEASE_ROLLBACK';
COMMENT ON COLUMN joint_iteration_run.status             IS '运行状态：QUEUED/RUNNING/SUCCEEDED/FAILED/CANCELED';
COMMENT ON COLUMN joint_iteration_run.attempt            IS '执行尝试序号（租约过期回收后递增）';
COMMENT ON COLUMN joint_iteration_run.payload            IS '作业输入载荷 JSONB（符合执行器契约 Schema）';
COMMENT ON COLUMN joint_iteration_run.result             IS '作业输出结构化结果 JSONB';
COMMENT ON COLUMN joint_iteration_run.error_code         IS '失败错误码';
COMMENT ON COLUMN joint_iteration_run.error_message      IS '失败详细信息';
COMMENT ON COLUMN joint_iteration_run.lease_owner        IS '当前租约持有执行器节点名';
COMMENT ON COLUMN joint_iteration_run.lease_expires_at   IS '租约过期时间';
COMMENT ON COLUMN joint_iteration_run.heartbeat_at       IS '最近心跳续租时间';
COMMENT ON COLUMN joint_iteration_run.cancel_requested   IS '是否已请求取消（执行器在安全点退出）';
COMMENT ON COLUMN joint_iteration_run.idempotency_key    IS '作业幂等派发键';
COMMENT ON COLUMN joint_iteration_run.created_by         IS '触发人用户 ID';
COMMENT ON COLUMN joint_iteration_run.created_at         IS '创建时间';
COMMENT ON COLUMN joint_iteration_run.updated_at         IS '更新时间';
COMMENT ON COLUMN joint_iteration_run.started_at         IS '开始执行时间';
COMMENT ON COLUMN joint_iteration_run.finished_at        IS '完成时间';

-- =============================================================================
-- 9. 不可变审计事件流水表（joint_iteration_event）
-- =============================================================================
CREATE TABLE joint_iteration_event (
    id                 bigserial    PRIMARY KEY,
    joint_iteration_id bigint       NOT NULL REFERENCES joint_iteration (id) ON DELETE CASCADE,
    revision_id        bigint       REFERENCES joint_iteration_revision (id) ON DELETE SET NULL,
    revision           integer,
    project_id         bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    seq                integer      NOT NULL,
    event_type         varchar(48)  NOT NULL,
    actor_id           bigint       REFERENCES app_user (id),
    message            text         NOT NULL,
    data               jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at         timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_jie_seq  CHECK (seq >= 1),
    CONSTRAINT ck_jie_data CHECK (jsonb_typeof(data) = 'object'),
    CONSTRAINT uk_jie_seq  UNIQUE (joint_iteration_id, seq)
);

CREATE INDEX idx_jie_project_time ON joint_iteration_event (project_id, created_at DESC, id DESC);
CREATE INDEX idx_jie_ji_rev       ON joint_iteration_event (joint_iteration_id, revision, seq);

COMMENT ON TABLE  joint_iteration_event                    IS '联合迭代发布不可变审计事件流水表（只追加，seq 在集合内单调递增）';
COMMENT ON COLUMN joint_iteration_event.id                 IS '主键';
COMMENT ON COLUMN joint_iteration_event.joint_iteration_id IS '所属联合迭代集 ID';
COMMENT ON COLUMN joint_iteration_event.revision_id        IS '关联清单版本 ID（可空）';
COMMENT ON COLUMN joint_iteration_event.revision           IS '关联清单版本号（可空）';
COMMENT ON COLUMN joint_iteration_event.project_id         IS '所属项目 ID';
COMMENT ON COLUMN joint_iteration_event.seq                IS '同一联合迭代集内的事件序号（从 1 递增）';
COMMENT ON COLUMN joint_iteration_event.event_type         IS '事件类型（如 JI_CREATED/REVISION_CREATED/PRECHECK_PASSED/CONFLICT_DETECTED/PUBLISHED/ROLLED_BACK）';
COMMENT ON COLUMN joint_iteration_event.actor_id           IS '操作人用户 ID（系统/执行器触发时可空）';
COMMENT ON COLUMN joint_iteration_event.message            IS '可读审计消息';
COMMENT ON COLUMN joint_iteration_event.data               IS '结构化附加数据 JSONB（严禁含令牌或密钥）';
COMMENT ON COLUMN joint_iteration_event.created_at         IS '事件发生时间';

-- =============================================================================
-- 10. 增量扩展执行器节点释放作业开关（非破坏性）
-- =============================================================================
ALTER TABLE ai_executor_node
    ADD COLUMN IF NOT EXISTS allow_release_runs boolean NOT NULL DEFAULT true;

COMMENT ON COLUMN ai_executor_node.allow_release_runs IS '是否允许领取联合迭代发布原子作业（RELEASE_*）';

-- =============================================================================
-- 11. 通用 updated_at 触发器绑定（复用 V1 trg_set_updated_at）
-- =============================================================================
CREATE TRIGGER tg_project_release_policy_updated_at
    BEFORE UPDATE ON project_release_policy
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();

CREATE TRIGGER tg_delivery_candidate_updated_at
    BEFORE UPDATE ON delivery_candidate
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();

CREATE TRIGGER tg_joint_iteration_updated_at
    BEFORE UPDATE ON joint_iteration
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();

CREATE TRIGGER tg_joint_iteration_revision_updated_at
    BEFORE UPDATE ON joint_iteration_revision
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();

CREATE TRIGGER tg_joint_iteration_member_updated_at
    BEFORE UPDATE ON joint_iteration_member
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();

CREATE TRIGGER tg_joint_iteration_conflict_resolution_updated_at
    BEFORE UPDATE ON joint_iteration_conflict_resolution
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();

CREATE TRIGGER tg_joint_iteration_run_updated_at
    BEFORE UPDATE ON joint_iteration_run
    FOR EACH ROW EXECUTE FUNCTION trg_set_updated_at();
