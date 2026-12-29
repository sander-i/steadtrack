-- =============================================================================
-- SteadTrack 项目管理服务 —— AI 合并集（AI Merge Set）与集成/发布执行（STEADTRACK-99）
-- 文件: V26__ai_merge_set.sql
-- 目标库: PostgreSQL 16
-- 前置: V16__ai_automation.sql、V25__ai_job_archive.sql
--
-- 设计要点:
--   * ai_merge_set 表示一次集成/发布单元；branch_name = agent/set/<id>，仅允许写该分支。
--   * ai_merge_set_member 支持 TASK（agent/<itemKey>）与 SET（子合并集）两类成员；
--     active=true 表示该成员行当前持有所有权（set 被 supersede/cancel 时置 false，记录保留）。
--   * ai_merge_set_event 只追加；ai_merge_set_run 为独立执行队列，不占用 ai_job.stage。
--   * ai_merge_gate 为短租约行级互斥（默认 TTL 30s），仅 final recheck + merge API 持有。
--   * 成员冲突文件以 jsonb 数组保存；source/child/set SHA 捕获后不可变。
-- =============================================================================

-- =============================================================================
-- 1. AI 合并集
-- =============================================================================
CREATE TABLE ai_merge_set (
    id                  bigserial    PRIMARY KEY,
    project_id          bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    base_branch         varchar(255) NOT NULL,
    base_sha            varchar(64)  NOT NULL,
    branch_name         varchar(255) NOT NULL,
    head_sha            varchar(64),
    status              varchar(24)  NOT NULL,
    parent_set_id       bigint       REFERENCES ai_merge_set (id),
    created_from_job_id bigint       REFERENCES ai_job (id) ON DELETE SET NULL,
    mr_iid              bigint,
    mr_url              text,
    approval_required   boolean      NOT NULL DEFAULT true,
    approval_granted    boolean      NOT NULL DEFAULT false,
    approval_sha        varchar(64),
    approved_by         bigint       REFERENCES app_user (id),
    approved_at         timestamptz,
    approval_note       text,
    test_status         varchar(16)  NOT NULL DEFAULT 'PENDING',
    test_head_sha       varchar(64),
    conflict_attempts   integer      NOT NULL DEFAULT 0,
    superseded_by_set_id bigint      REFERENCES ai_merge_set (id),
    failure_reason      text,
    dedupe_key          varchar(160),
    idempotency_key     varchar(128),
    version             bigint       NOT NULL DEFAULT 0,
    created_by          bigint       REFERENCES app_user (id),
    created_at          timestamptz  NOT NULL DEFAULT now(),
    updated_at          timestamptz  NOT NULL DEFAULT now(),
    merged_at           timestamptz,
    CONSTRAINT ck_ai_merge_set_status CHECK (status IN (
        'INTEGRATING', 'NEEDS_RESOLUTION', 'VERIFYING', 'WAITING_HUMAN',
        'WAITING_APPROVAL', 'READY', 'MERGING', 'MERGED', 'FAILED', 'SUPERSEDED', 'CANCELED'
    )),
    CONSTRAINT ck_ai_merge_set_test_status CHECK (test_status IN (
        'PENDING', 'RUNNING', 'PASSED', 'FAILED', 'SKIPPED'
    )),
    CONSTRAINT ck_ai_merge_set_conflict_attempts CHECK (conflict_attempts >= 0),
    CONSTRAINT uk_ai_merge_set_branch UNIQUE (branch_name)
);

-- 仅活动合并集参与去重：终态（MERGED/FAILED/SUPERSEDED/CANCELED）保留历史 dedupe_key，但不阻塞重新创建。
CREATE UNIQUE INDEX uk_ai_merge_set_dedupe_active
    ON ai_merge_set (dedupe_key)
    WHERE dedupe_key IS NOT NULL
      AND status NOT IN ('MERGED', 'FAILED', 'SUPERSEDED', 'CANCELED');

COMMENT ON TABLE  ai_merge_set                      IS 'AI 合并集：多个 TASK 分支/子合并集集成到 agent/set/<id> 并统一验证、审批、发布（STEADTRACK-99）';
COMMENT ON COLUMN ai_merge_set.id                   IS '合并集 ID；branch_name 固定为 agent/set/<id>';
COMMENT ON COLUMN ai_merge_set.project_id           IS '所属项目 ID';
COMMENT ON COLUMN ai_merge_set.base_branch          IS '目标基线分支（通常为 main 或项目 workspace defaultBranch）';
COMMENT ON COLUMN ai_merge_set.base_sha             IS '捕获时的基线提交 SHA（不可变；base 前进后由 refresh/SYNC_BASE 更新）';
COMMENT ON COLUMN ai_merge_set.branch_name          IS '集成分支名：agent/set/<id>（只写该分支，禁止 force push）';
COMMENT ON COLUMN ai_merge_set.head_sha             IS '集成分支当前 head SHA（null 表示尚未创建）';
COMMENT ON COLUMN ai_merge_set.status               IS '状态：INTEGRATING/NEEDS_RESOLUTION/VERIFYING/WAITING_HUMAN/WAITING_APPROVAL/READY/MERGING/MERGED/FAILED/SUPERSEDED/CANCELED';
COMMENT ON COLUMN ai_merge_set.parent_set_id        IS '父合并集 ID（refresh/嵌套链引用）';
COMMENT ON COLUMN ai_merge_set.created_from_job_id  IS '触发创建该合并集的 AI 任务 ID（可空）';
COMMENT ON COLUMN ai_merge_set.mr_iid               IS 'GitLab MR IID（集成分支 -> base 分支）';
COMMENT ON COLUMN ai_merge_set.mr_url               IS 'GitLab MR 链接';
COMMENT ON COLUMN ai_merge_set.approval_required    IS '是否要求发布审批，默认 true';
COMMENT ON COLUMN ai_merge_set.approval_granted     IS '是否已批准发布';
COMMENT ON COLUMN ai_merge_set.approval_sha         IS '审批绑定的 head SHA；head 变化后审批失效';
COMMENT ON COLUMN ai_merge_set.approved_by          IS '审批人用户 ID';
COMMENT ON COLUMN ai_merge_set.approved_at          IS '审批时间';
COMMENT ON COLUMN ai_merge_set.approval_note        IS '审批备注';
COMMENT ON COLUMN ai_merge_set.test_status          IS '合并验证状态：PENDING/RUNNING/PASSED/FAILED/SKIPPED';
COMMENT ON COLUMN ai_merge_set.test_head_sha        IS '验证结果绑定的 head SHA';
COMMENT ON COLUMN ai_merge_set.conflict_attempts    IS '冲突自动解决累计次数';
COMMENT ON COLUMN ai_merge_set.superseded_by_set_id IS '被哪个 refresh 合并集取代（SUPERSEDED 时填写）';
COMMENT ON COLUMN ai_merge_set.failure_reason       IS '失败原因（FAILED/WAITING_HUMAN 等）';
COMMENT ON COLUMN ai_merge_set.dedupe_key           IS '去重键 sha1(projectId|baseBranch|baseSha|sorted members)';
COMMENT ON COLUMN ai_merge_set.idempotency_key      IS '调用方幂等键';
COMMENT ON COLUMN ai_merge_set.version              IS '乐观锁版本号';
COMMENT ON COLUMN ai_merge_set.created_by           IS '创建人用户 ID';
COMMENT ON COLUMN ai_merge_set.created_at           IS '创建时间';
COMMENT ON COLUMN ai_merge_set.updated_at           IS '更新时间';
COMMENT ON COLUMN ai_merge_set.merged_at            IS '最终合并完成时间';

CREATE INDEX idx_ai_merge_set_project_status ON ai_merge_set (project_id, status);
CREATE INDEX idx_ai_merge_set_base_status    ON ai_merge_set (project_id, base_branch, status);
CREATE INDEX idx_ai_merge_set_parent         ON ai_merge_set (parent_set_id);

-- =============================================================================
-- 2. 合并集成员
-- =============================================================================
CREATE TABLE ai_merge_set_member (
    id                    bigserial    PRIMARY KEY,
    set_id                bigint       NOT NULL REFERENCES ai_merge_set (id) ON DELETE CASCADE,
    member_type           varchar(8)   NOT NULL,
    task_item_id          bigint       REFERENCES work_item (id) ON DELETE CASCADE,
    release_job_id        bigint       REFERENCES ai_job (id) ON DELETE SET NULL,
    child_set_id          bigint       REFERENCES ai_merge_set (id) ON DELETE CASCADE,
    source_branch         varchar(255) NOT NULL,
    source_sha            varchar(64)  NOT NULL,
    merge_order           integer      NOT NULL,
    merge_status          varchar(16)  NOT NULL DEFAULT 'PENDING',
    merge_commit_sha      varchar(64),
    conflict_files        jsonb        NOT NULL DEFAULT '[]'::jsonb,
    resolution_attempts   integer      NOT NULL DEFAULT 0,
    resolved_by           varchar(16),
    resolved_at           timestamptz,
    resolution_commit_sha varchar(64),
    active                boolean      NOT NULL DEFAULT true,
    created_at            timestamptz  NOT NULL DEFAULT now(),
    updated_at            timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_merge_member_type CHECK (member_type IN ('TASK', 'SET')),
    CONSTRAINT ck_ai_merge_member_status CHECK (merge_status IN (
        'PENDING', 'MERGING', 'MERGED', 'CONFLICT', 'RESOLVED', 'FAILED'
    )),
    CONSTRAINT ck_ai_merge_member_order CHECK (merge_order >= 1),
    CONSTRAINT ck_ai_merge_member_attempts CHECK (resolution_attempts >= 0),
    CONSTRAINT ck_ai_merge_member_conflict_files CHECK (jsonb_typeof(conflict_files) = 'array'),
    CONSTRAINT uk_ai_merge_member_order UNIQUE (set_id, merge_order)
);

COMMENT ON TABLE  ai_merge_set_member                       IS '合并集成员：TASK 引用工作项/TASK 源分支，SET 引用子合并集分支（source SHA 捕获后不可变）';
COMMENT ON COLUMN ai_merge_set_member.set_id                IS '所属合并集 ID';
COMMENT ON COLUMN ai_merge_set_member.member_type           IS '成员类型：TASK | SET';
COMMENT ON COLUMN ai_merge_set_member.task_item_id          IS 'TASK 成员对应工作项 ID';
COMMENT ON COLUMN ai_merge_set_member.release_job_id        IS 'TASK 成员对应 release/成功任务 ID（可空）';
COMMENT ON COLUMN ai_merge_set_member.child_set_id          IS 'SET 成员对应子合并集 ID';
COMMENT ON COLUMN ai_merge_set_member.source_branch         IS '源分支：TASK 为 agent/<itemKey>，SET 为子集 branch_name';
COMMENT ON COLUMN ai_merge_set_member.source_sha            IS '捕获时的源分支提交 SHA（不可变）';
COMMENT ON COLUMN ai_merge_set_member.merge_order           IS '合并顺序（从 1 递增，同一 set 内唯一）';
COMMENT ON COLUMN ai_merge_set_member.merge_status          IS '成员合并状态：PENDING/MERGING/MERGED/CONFLICT/RESOLVED/FAILED';
COMMENT ON COLUMN ai_merge_set_member.merge_commit_sha      IS '该成员并入集成分支产生的 merge commit SHA';
COMMENT ON COLUMN ai_merge_set_member.conflict_files        IS '冲突文件列表 JSON 数组';
COMMENT ON COLUMN ai_merge_set_member.resolution_attempts   IS '该成员冲突自动解决尝试次数';
COMMENT ON COLUMN ai_merge_set_member.resolved_by           IS '解决人：AI | HUMAN';
COMMENT ON COLUMN ai_merge_set_member.resolved_at           IS '冲突解决时间';
COMMENT ON COLUMN ai_merge_set_member.resolution_commit_sha IS '冲突解决的提交/合并 SHA';
COMMENT ON COLUMN ai_merge_set_member.active                IS '是否仍持有所有权；set 被 supersede/cancel 时置 false（记录保留）';
COMMENT ON COLUMN ai_merge_set_member.created_at            IS '创建时间';
COMMENT ON COLUMN ai_merge_set_member.updated_at            IS '更新时间';

CREATE UNIQUE INDEX uk_ai_merge_member_active_task
    ON ai_merge_set_member (task_item_id) WHERE active AND member_type = 'TASK';
CREATE UNIQUE INDEX uk_ai_merge_member_active_set
    ON ai_merge_set_member (child_set_id) WHERE active AND member_type = 'SET';
CREATE INDEX idx_ai_merge_member_task    ON ai_merge_set_member (task_item_id);
CREATE INDEX idx_ai_merge_member_child   ON ai_merge_set_member (child_set_id);
CREATE INDEX idx_ai_merge_member_release ON ai_merge_set_member (release_job_id);

-- =============================================================================
-- 3. 合并集事件（只追加）
-- =============================================================================
CREATE TABLE ai_merge_set_event (
    id          bigserial    PRIMARY KEY,
    set_id      bigint       NOT NULL REFERENCES ai_merge_set (id) ON DELETE CASCADE,
    project_id  bigint,
    seq         integer      NOT NULL DEFAULT 1,
    event_type  varchar(48)  NOT NULL,
    member_id   bigint,
    message     text         NOT NULL,
    data        jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_ai_merge_event_seq CHECK (seq >= 1),
    CONSTRAINT ck_ai_merge_event_data CHECK (jsonb_typeof(data) = 'object'),
    CONSTRAINT uk_ai_merge_event_seq UNIQUE (set_id, seq)
);

COMMENT ON TABLE  ai_merge_set_event            IS '合并集审计事件（只追加），seq 在 set 内递增';
COMMENT ON COLUMN ai_merge_set_event.set_id     IS '所属合并集 ID';
COMMENT ON COLUMN ai_merge_set_event.project_id IS '项目 ID（便于按项目查询）';
COMMENT ON COLUMN ai_merge_set_event.seq        IS '同一合并集内事件序号，从 1 递增';
COMMENT ON COLUMN ai_merge_set_event.event_type IS '事件类型：SET_CREATED/CONFLICT_DETECTED/RESOLVED/SET_APPROVED/SET_MERGED 等';
COMMENT ON COLUMN ai_merge_set_event.member_id  IS '相关成员 ID（可空）';
COMMENT ON COLUMN ai_merge_set_event.message    IS '事件消息';
COMMENT ON COLUMN ai_merge_set_event.data       IS '事件附加数据 JSON（不含密钥）';
COMMENT ON COLUMN ai_merge_set_event.created_at IS '事件时间';

CREATE INDEX idx_ai_merge_event_set     ON ai_merge_set_event (set_id, seq);
CREATE INDEX idx_ai_merge_event_project ON ai_merge_set_event (project_id, created_at DESC);

-- =============================================================================
-- 4. 合并集运行队列（SET_INTEGRATE / SET_RESOLVE，不进 ai_job.stage）
-- =============================================================================
CREATE TABLE ai_merge_set_run (
    id               bigserial    PRIMARY KEY,
    set_id           bigint       NOT NULL REFERENCES ai_merge_set (id) ON DELETE CASCADE,
    project_id       bigint       NOT NULL,
    run_type         varchar(24)  NOT NULL,
    status           varchar(16)  NOT NULL,
    attempt          integer      NOT NULL DEFAULT 1,
    payload          jsonb        NOT NULL DEFAULT '{}'::jsonb,
    result           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    error_code       varchar(48),
    error_message    text,
    lease_owner      varchar(128),
    lease_expires_at timestamptz,
    heartbeat_at     timestamptz,
    cancel_requested boolean      NOT NULL DEFAULT false,
    idempotency_key  varchar(128),
    created_at       timestamptz  NOT NULL DEFAULT now(),
    updated_at       timestamptz  NOT NULL DEFAULT now(),
    started_at       timestamptz,
    finished_at      timestamptz,
    CONSTRAINT ck_ai_merge_run_type CHECK (run_type IN ('SET_INTEGRATE', 'SET_RESOLVE')),
    CONSTRAINT ck_ai_merge_run_status CHECK (status IN (
        'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED'
    )),
    CONSTRAINT ck_ai_merge_run_attempt CHECK (attempt >= 1)
);

COMMENT ON TABLE  ai_merge_set_run                  IS '合并集执行运行队列（SET_INTEGRATE/SET_RESOLVE），由执行器租约领取执行';
COMMENT ON COLUMN ai_merge_set_run.set_id           IS '所属合并集 ID';
COMMENT ON COLUMN ai_merge_set_run.project_id       IS '项目 ID';
COMMENT ON COLUMN ai_merge_set_run.run_type         IS '运行类型：SET_INTEGRATE | SET_RESOLVE';
COMMENT ON COLUMN ai_merge_set_run.status           IS '状态：QUEUED/RUNNING/SUCCEEDED/FAILED/CANCELED';
COMMENT ON COLUMN ai_merge_set_run.attempt          IS '执行尝试序号（过期回收后递增）';
COMMENT ON COLUMN ai_merge_set_run.payload          IS '运行参数 JSON（SET_INTEGRATE / SET_RESOLVE 载荷）';
COMMENT ON COLUMN ai_merge_set_run.result           IS '执行结果 JSON';
COMMENT ON COLUMN ai_merge_set_run.error_code       IS '失败错误码';
COMMENT ON COLUMN ai_merge_set_run.error_message    IS '失败错误信息';
COMMENT ON COLUMN ai_merge_set_run.lease_owner      IS '租约持有者（执行器节点名）';
COMMENT ON COLUMN ai_merge_set_run.lease_expires_at IS '租约过期时间';
COMMENT ON COLUMN ai_merge_set_run.heartbeat_at     IS '最近心跳时间';
COMMENT ON COLUMN ai_merge_set_run.cancel_requested IS '是否请求取消运行（执行器在安全点终止）';
COMMENT ON COLUMN ai_merge_set_run.idempotency_key  IS '幂等键（避免重复派发相同 run）';
COMMENT ON COLUMN ai_merge_set_run.created_at       IS '创建时间';
COMMENT ON COLUMN ai_merge_set_run.updated_at       IS '更新时间';
COMMENT ON COLUMN ai_merge_set_run.started_at       IS '开始执行时间';
COMMENT ON COLUMN ai_merge_set_run.finished_at      IS '结束时间';

CREATE INDEX idx_ai_merge_run_status ON ai_merge_set_run (status, created_at);
CREATE INDEX idx_ai_merge_run_set    ON ai_merge_set_run (set_id);

-- =============================================================================
-- 5. 短租约合并闸门（final recheck + merge API 期间持有，默认 TTL 30s）
-- =============================================================================
CREATE TABLE ai_merge_gate (
    project_id   bigint       NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    base_branch  varchar(255) NOT NULL,
    owner_token  varchar(128),
    holder       varchar(128),
    acquired_at  timestamptz,
    expires_at   timestamptz  NOT NULL,
    PRIMARY KEY (project_id, base_branch)
);

COMMENT ON TABLE  ai_merge_gate              IS '合并短租约闸门：同一项目基线分支的 final recheck + merge API 互斥（过期可接管）';
COMMENT ON COLUMN ai_merge_gate.project_id   IS '项目 ID';
COMMENT ON COLUMN ai_merge_gate.base_branch  IS '目标基线分支';
COMMENT ON COLUMN ai_merge_gate.owner_token  IS '租约持有令牌（UUID）；释放时校验匹配';
COMMENT ON COLUMN ai_merge_gate.holder       IS '持有者描述（节点名或操作者）';
COMMENT ON COLUMN ai_merge_gate.acquired_at  IS '获取时间';
COMMENT ON COLUMN ai_merge_gate.expires_at   IS '租约过期时间';

-- =============================================================================
-- 6. AI 任务关联合并集
-- =============================================================================
ALTER TABLE ai_job ADD COLUMN merge_set_id bigint REFERENCES ai_merge_set (id) ON DELETE SET NULL;

COMMENT ON COLUMN ai_job.merge_set_id IS '关联的 AI 合并集 ID（任务作为合并集叶子成员时记录）';

CREATE INDEX idx_ai_job_merge_set ON ai_job (merge_set_id);
