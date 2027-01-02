-- =============================================================================
-- SteadTrack 项目管理服务 —— 统计派生表
-- 文件: V5__stats_tables.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 对齐上游: docs/2026-12-06-SteadTrack-架构设计.md §6.3 / §8.4
--   * fact_state_interval：连续状态类别区间，可重建。
--   * stat_daily：日快照，幂等 upsert。
--   * stat_rebuild_log：重建审计。
--   * stat_meta：口径版本。
--
-- 关键设计（架构设计 §6.3 明确）:
--   duration_seconds **不是生成列**：GENERATED ALWAYS AS ... STORED 要求表达式 immutable，
--   而 COALESCE(left_at, now()) 含 now()（stable），PostgreSQL 会拒绝建表。
--   因此 duration_seconds 是普通列，由重建 SQL 一次求值写入；进行中区间查询侧现算 now()-entered_at。
-- =============================================================================


-- =============================================================================
-- 1. 状态区间事实表  (FR-STAT-04 / FR-STAT-05)
-- =============================================================================
CREATE TABLE fact_state_interval (
    id                bigserial    PRIMARY KEY,
    item_id           bigint       NOT NULL,
    project_id        bigint       NOT NULL,
    item_type         varchar(16)  NOT NULL,              -- REQUIREMENT/BUG/TASK（冗余，避免每次 join）
    category          varchar(16)  NOT NULL,              -- todo/doing/done/canceled
    entered_at        timestamptz  NOT NULL,
    left_at           timestamptz,                        -- NULL = 仍在进行
    duration_seconds  bigint,                             -- 由重建 SQL 写入（不能用生成列，见文件头）
    calc_version      smallint     NOT NULL DEFAULT 1,
    is_reopen         boolean      NOT NULL DEFAULT false,-- 该区间由 done→doing 产生（FR-STAT-05）
    created_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_fsi_category  CHECK (category IN ('todo', 'doing', 'done', 'canceled')),
    CONSTRAINT ck_fsi_item_type CHECK (item_type IN ('REQUIREMENT', 'BUG', 'TASK')),
    CONSTRAINT ck_fsi_span      CHECK (left_at IS NULL OR left_at >= entered_at)
);

COMMENT ON TABLE  fact_state_interval                  IS '状态区间事实表（FR-STAT-04/05）；由事件表全量重建，DELETE+INSERT 幂等';
COMMENT ON COLUMN fact_state_interval.id               IS '主键';
COMMENT ON COLUMN fact_state_interval.item_id          IS '工作项 ID；无物理外键（重建时整表替换，且需保留已删项历史）';
COMMENT ON COLUMN fact_state_interval.project_id       IS '冗余项目 ID';
COMMENT ON COLUMN fact_state_interval.item_type        IS '冗余类型：REQUIREMENT/BUG/TASK';
COMMENT ON COLUMN fact_state_interval.category         IS '区间所处类别';
COMMENT ON COLUMN fact_state_interval.entered_at       IS '进入时间（闭区间起点）';
COMMENT ON COLUMN fact_state_interval.left_at          IS '离开时间（开区间终点）；NULL 表示仍在进行';
COMMENT ON COLUMN fact_state_interval.duration_seconds IS '区间时长（秒）；重建时按 COALESCE(left_at, now()) - entered_at 一次性求值，进行中区间为「截至重建时刻」的快照值';
COMMENT ON COLUMN fact_state_interval.calc_version     IS '统计口径版本';
COMMENT ON COLUMN fact_state_interval.is_reopen        IS '便捷标记：该区间是否由 done→doing 重开产生；权威口径仍以架构设计 §6.5.2 的 reopen_cnt CTE 为准';
COMMENT ON COLUMN fact_state_interval.created_at       IS '记录创建时间（重建时间）';

-- 区间不重叠兜底：同工作项区间不允许重叠。
--   架构设计 §6.4 的重建算法依赖 gaps-and-islands，理论上不会重叠；
--   这里用排他约束兜底逻辑错误。需要 btree_gist 支持 bigint 的 GiST 等值。
CREATE EXTENSION IF NOT EXISTS btree_gist;
ALTER TABLE fact_state_interval
    ADD CONSTRAINT ex_fsi_no_overlap
    EXCLUDE USING gist (item_id WITH =, tstzrange(entered_at, left_at) WITH &&);

-- 当前区间唯一：每个工作项至多一条未闭合区间
CREATE UNIQUE INDEX uk_fsi_open ON fact_state_interval (item_id) WHERE left_at IS NULL;

-- 查询索引
CREATE INDEX idx_fsi_item          ON fact_state_interval (item_id, entered_at);
CREATE INDEX idx_fsi_proj_time     ON fact_state_interval (project_id, entered_at, left_at);
CREATE INDEX idx_fsi_proj_cat      ON fact_state_interval (project_id, category, entered_at);
CREATE INDEX idx_fsi_proj_type_cat ON fact_state_interval (project_id, item_type, category, entered_at);
CREATE INDEX idx_fsi_reopen        ON fact_state_interval (project_id, entered_at) WHERE is_reopen;


-- =============================================================================
-- 2. 日统计快照  (FR-STAT-01~07)
-- =============================================================================
CREATE TABLE stat_daily (
    stat_date         date          NOT NULL,
    project_id        bigint        NOT NULL REFERENCES project (id) ON DELETE CASCADE,
    item_type         varchar(16)   NOT NULL,
    open_cnt          int           NOT NULL DEFAULT 0,   -- 日终未完成数（todo+doing）
    new_cnt           int           NOT NULL DEFAULT 0,
    done_cnt          int           NOT NULL DEFAULT 0,   -- 当日进入 done 的次数（重开再完成计多次）
    done_item_cnt     int           NOT NULL DEFAULT 0,   -- 当日完成的工作项去重数（评审决策 D-03，供完成率分子）
    reopen_cnt        int           NOT NULL DEFAULT 0,
    canceled_cnt      int           NOT NULL DEFAULT 0,
    avg_cycle_hours   numeric(10,2),                      -- 当日完成项平均周期（展示用）
    cycle_sum_hours   numeric(14,2) NOT NULL DEFAULT 0,   -- 供区间平均
    cycle_cnt         int           NOT NULL DEFAULT 0,
    median_cycle_hours numeric(10,2),                     -- 当日完成项周期中位数（FR-STAT-04）
    overdue_cnt       int           NOT NULL DEFAULT 0,   -- 日终逾期数（快照）
    calc_version      smallint      NOT NULL DEFAULT 1,
    created_at        timestamptz   NOT NULL DEFAULT now(),
    updated_at        timestamptz   NOT NULL DEFAULT now(),
    PRIMARY KEY (stat_date, project_id, item_type),
    CONSTRAINT ck_stat_daily_type CHECK (item_type IN ('REQUIREMENT', 'BUG', 'TASK')),
    CONSTRAINT ck_stat_daily_cnts CHECK (open_cnt >= 0 AND new_cnt >= 0 AND done_cnt >= 0
                                      AND done_item_cnt >= 0 AND done_item_cnt <= done_cnt
                                      AND reopen_cnt >= 0 AND canceled_cnt >= 0 AND overdue_cnt >= 0),
    CONSTRAINT ck_stat_daily_cycle CHECK (avg_cycle_hours IS NULL OR avg_cycle_hours >= 0)
);

COMMENT ON TABLE  stat_daily                    IS '日统计快照表（FR-STAT-01~07）；可由区间表重建；夜间调度按日 UPSERT';
COMMENT ON COLUMN stat_daily.stat_date          IS '统计自然日（Asia/Shanghai），主键之一';
COMMENT ON COLUMN stat_daily.project_id         IS '项目 ID，主键之一';
COMMENT ON COLUMN stat_daily.item_type          IS '类型，主键之一';
COMMENT ON COLUMN stat_daily.open_cnt           IS '日终未完成数（todo+doing）';
COMMENT ON COLUMN stat_daily.new_cnt            IS '当日新增数';
COMMENT ON COLUMN stat_daily.done_cnt           IS '当日进入 done 的次数（重开再完成计多次）';
COMMENT ON COLUMN stat_daily.done_item_cnt      IS '当日完成的工作项去重数（完成率分子，评审决策 D-03）';
COMMENT ON COLUMN stat_daily.reopen_cnt         IS '当日重开次数';
COMMENT ON COLUMN stat_daily.canceled_cnt       IS '当日取消数';
COMMENT ON COLUMN stat_daily.avg_cycle_hours    IS '当日完成项平均周期（小时），趋势图用';
COMMENT ON COLUMN stat_daily.cycle_sum_hours    IS '当日完成项周期总和（小时），供区间平均';
COMMENT ON COLUMN stat_daily.cycle_cnt          IS '当日完成项数，供平均';
COMMENT ON COLUMN stat_daily.median_cycle_hours IS '当日完成项周期中位数（小时），FR-STAT-04';
COMMENT ON COLUMN stat_daily.overdue_cnt        IS '日终逾期数（快照）';
COMMENT ON COLUMN stat_daily.calc_version       IS '统计口径版本';
COMMENT ON COLUMN stat_daily.created_at         IS '创建时间';
COMMENT ON COLUMN stat_daily.updated_at         IS '更新时间，UPSERT 时刷新';

CREATE INDEX idx_stat_daily_proj_date ON stat_daily (project_id, stat_date);
CREATE INDEX idx_stat_daily_date      ON stat_daily (stat_date);


-- =============================================================================
-- 3. 重建审计  (架构设计 §6.4.4)
-- =============================================================================
CREATE TABLE stat_rebuild_log (
    id            bigserial    PRIMARY KEY,
    project_id    bigint       NOT NULL,
    started_at    timestamptz  NOT NULL DEFAULT now(),
    finished_at   timestamptz,
    interval_rows bigint       NOT NULL DEFAULT 0,
    status        varchar(16)  NOT NULL DEFAULT 'RUNNING',
    error_summary text,
    calc_version  smallint     NOT NULL DEFAULT 1,
    CONSTRAINT ck_rebuild_status CHECK (status IN ('RUNNING', 'OK', 'FAILED'))
);

COMMENT ON TABLE  stat_rebuild_log               IS '统计重建审计表；每次重建写一行，便于排障';
COMMENT ON COLUMN stat_rebuild_log.id            IS '主键';
COMMENT ON COLUMN stat_rebuild_log.project_id    IS '项目 ID';
COMMENT ON COLUMN stat_rebuild_log.started_at    IS '开始时间';
COMMENT ON COLUMN stat_rebuild_log.finished_at   IS '结束时间';
COMMENT ON COLUMN stat_rebuild_log.interval_rows IS '重建写入的区间行数';
COMMENT ON COLUMN stat_rebuild_log.status        IS '状态：RUNNING/OK/FAILED';
COMMENT ON COLUMN stat_rebuild_log.error_summary IS '失败异常摘要';
COMMENT ON COLUMN stat_rebuild_log.calc_version  IS '统计口径版本';

CREATE INDEX idx_rebuild_log_project ON stat_rebuild_log (project_id, started_at DESC);
CREATE INDEX idx_rebuild_log_status  ON stat_rebuild_log (status, started_at DESC);


-- =============================================================================
-- 4. 口径版本  (架构设计 §6.1 第 3 条)
-- =============================================================================
CREATE TABLE stat_meta (
    calc_version  smallint     PRIMARY KEY,
    effective_from date        NOT NULL,
    description   text         NOT NULL,
    created_at    timestamptz  NOT NULL DEFAULT now()
);

COMMENT ON TABLE  stat_meta                IS '统计口径版本表；口径变更时新增一行，旧报表可按旧版本重算';
COMMENT ON COLUMN stat_meta.calc_version   IS '口径版本号，主键';
COMMENT ON COLUMN stat_meta.effective_from IS '生效日期';
COMMENT ON COLUMN stat_meta.description    IS '口径说明（页面展示给用户）';
COMMENT ON COLUMN stat_meta.created_at     IS '创建时间';

-- =============================================================================
-- 5. 只读视图：状态类别映射  (架构设计 §4.1 stats → project 只读边界)
--    统计模块实时查询逾期时需要 state_id -> category；不直接 JOIN project 模块的
--    workflow_state 物理表，统一走该视图，守住模块边界。
-- =============================================================================
CREATE OR REPLACE VIEW v_state_category AS
SELECT ws.id AS state_id, ws.project_id, ws.category
  FROM workflow_state ws;

COMMENT ON VIEW v_state_category IS '只读视图：state_id -> category 映射（stats 模块用，避免跨模块直接 JOIN workflow_state）';

INSERT INTO stat_meta (calc_version, effective_from, description)
VALUES (1, DATE '2026-01-01', '口径 v1（2026-12-06 评审定稿）：完成按进入 done 区间计；完成率=当期去重完成项数/(期初未完成+当期新增)；平均周期取工作项最终完成时间，中位数；逾期=未完成且截止日<当日，逾期率=逾期数/当前未完成数；软删除保留删除前历史')
ON CONFLICT (calc_version) DO NOTHING;
