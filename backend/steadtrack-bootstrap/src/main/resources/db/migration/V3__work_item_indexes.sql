-- =============================================================================
-- SteadTrack 项目管理服务 —— 工作项索引
-- 文件: V3__work_item_indexes.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 对齐上游: docs/2026-12-06-SteadTrack-架构设计.md §8.3 / §8.4（V3 工作项索引）
--
-- 索引列顺序原则：等值过滤列在前，排序列在后，最后补主键保证稳定分页。
-- 所有业务索引加 WHERE deleted_at IS NULL，与「软删除排除」查询吻合。
-- =============================================================================


-- =============================================================================
-- 1. app_user
-- =============================================================================
-- uk_app_user_username_lower / uk_app_user_email 已在 V1（V2 种子依赖）
CREATE INDEX        idx_app_user_display_name_trgm ON app_user USING gin (display_name gin_trgm_ops);
CREATE INDEX        idx_app_user_status        ON app_user (status) WHERE deleted_at IS NULL;

-- refresh_token
CREATE UNIQUE INDEX uk_refresh_token_hash          ON refresh_token (token_hash);
CREATE INDEX        idx_refresh_token_user         ON refresh_token (user_id) WHERE revoked_at IS NULL;
CREATE INDEX        idx_refresh_token_family       ON refresh_token (family_id);
CREATE INDEX        idx_refresh_token_expires      ON refresh_token (expires_at);

-- login_attempt：主键 username_lower 已覆盖点查；补锁定清理索引
CREATE INDEX        idx_login_attempt_locked       ON login_attempt (locked_until) WHERE locked_until IS NOT NULL;


-- =============================================================================
-- 2. project / project_member / workflow_state
-- =============================================================================
CREATE UNIQUE INDEX uk_project_key             ON project (key);
CREATE INDEX        idx_project_status_updated ON project (status, updated_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX        idx_project_name_trgm      ON project USING gin (name gin_trgm_ops);
CREATE INDEX        idx_project_owner          ON project (owner_id) WHERE deleted_at IS NULL;

-- project_member：复合主键 (project_id, user_id) 已覆盖按项目查；补按用户查
CREATE INDEX        idx_pm_user                ON project_member (user_id);

CREATE UNIQUE INDEX uk_state_project_name      ON workflow_state (project_id, name);
CREATE INDEX        idx_state_project          ON workflow_state (project_id, sort);
CREATE INDEX        idx_state_project_category ON workflow_state (project_id, category);


-- =============================================================================
-- 3. work_item —— 列表 / 看板 / 统计主要索引
-- =============================================================================

-- 编号唯一
CREATE UNIQUE INDEX uk_work_item_item_key       ON work_item (item_key);
-- 项目内序号唯一（含软删；seq 不复用）
CREATE UNIQUE INDEX uk_work_item_project_seq    ON work_item (project_id, seq);

-- 列表默认视图：项目 + 未删除，按更新时间倒序（FR-ITEM-10）
CREATE INDEX idx_wi_project_updated             ON work_item (project_id, updated_at DESC) WHERE deleted_at IS NULL;
-- 按创建时间排序
CREATE INDEX idx_wi_project_created             ON work_item (project_id, created_at DESC) WHERE deleted_at IS NULL;
-- 优先级过滤 + 默认排序
CREATE INDEX idx_wi_project_priority            ON work_item (project_id, priority, updated_at DESC) WHERE deleted_at IS NULL;
-- 截止日排序 / 逾期筛选
--   注意：架构设计 §8.2 的 work_item 没有冗余 state_category 列，逾期需 JOIN workflow_state 取类别，
--   因此这里无法建「排除 done/canceled」的部分索引（部分索引谓词不能引用其他表）。
--   逾期查询走 idx_wi_due + JOIN workflow_state（架构设计 §8.3 亦如此约定）。
CREATE INDEX idx_wi_due                         ON work_item (project_id, due_date) WHERE deleted_at IS NULL AND due_date IS NOT NULL;

-- 看板：状态列 + 列内排序（FR-BOARD-01/02）
CREATE INDEX idx_wi_project_state               ON work_item (project_id, state_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_board_state_updated         ON work_item (project_id, state_id, updated_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_board_state_priority        ON work_item (project_id, state_id, priority, updated_at DESC) WHERE deleted_at IS NULL;

-- 泳道：负责人 / 模块（FR-BOARD-03）
CREATE INDEX idx_wi_assignee                    ON work_item (project_id, assignee_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_assignee_updated            ON work_item (project_id, assignee_id, updated_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_module                      ON work_item (project_id, module, updated_at DESC) WHERE deleted_at IS NULL AND module IS NOT NULL;

-- 类型筛选
CREATE INDEX idx_wi_project_type                ON work_item (project_id, type, updated_at DESC) WHERE deleted_at IS NULL;

-- 父子关系（FR-ITEM-05）
CREATE INDEX idx_wi_parent                      ON work_item (parent_id) WHERE parent_id IS NOT NULL;

-- 标签筛选（FR-ITEM-09）：labels @> ARRAY['x']
CREATE INDEX idx_wi_labels                      ON work_item USING gin (labels);

-- 关键字搜索（FR-ITEM-09）
CREATE INDEX idx_wi_title_trgm                  ON work_item USING gin (title gin_trgm_ops) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_description_trgm            ON work_item USING gin (description gin_trgm_ops) WHERE deleted_at IS NULL AND description IS NOT NULL;

-- 完成时间统计（FR-STAT-01/02）
CREATE INDEX idx_wi_closed                      ON work_item (project_id, closed_at) WHERE deleted_at IS NULL AND closed_at IS NOT NULL;
CREATE INDEX idx_wi_closed_type                 ON work_item (project_id, type, closed_at) WHERE deleted_at IS NULL AND closed_at IS NOT NULL;


-- =============================================================================
-- 4. work_item_event
-- =============================================================================
CREATE INDEX idx_wie_item_at ON work_item_event (item_id, at, id);
CREATE INDEX idx_wie_at      ON work_item_event (at);
CREATE INDEX idx_wie_field   ON work_item_event (field, at);


-- =============================================================================
-- 5. comment / external_link
-- =============================================================================
CREATE INDEX idx_comment_item     ON comment (item_id, created_at) WHERE deleted_at IS NULL;
CREATE INDEX idx_comment_author   ON comment (author_id, created_at DESC) WHERE deleted_at IS NULL;

CREATE UNIQUE INDEX uk_external_link        ON external_link (item_id, system, external_id);
CREATE INDEX        idx_external_link_lookup ON external_link (system, external_id);
