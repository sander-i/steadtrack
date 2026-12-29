-- =============================================================================
-- SteadTrack 项目管理服务 —— 模糊搜索索引（pg_trgm）
-- 文件: V10__search_indexes.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql（建表；pg_trgm 扩展已在 V1 创建）、
--       V3__work_item_indexes.sql（部分 trgm 索引）
--
-- 背景:
--   用户 / 项目 / 工作项的 keyword 搜索用 ILIKE '%kw%'，B-Tree 索引无法命中，
--   数据量增大后退化为全表扫描。本迁移为仍缺索引的列补 GIN trigram 索引。
--
-- 与 V3 的关系（不重复建索引）:
--   V3 已建以下 trgm 索引，本迁移有意跳过，避免同一列出现两份 GIN 索引：
--     * app_user.display_name  → idx_app_user_display_name_trgm
--     * project.name           → idx_project_name_trgm
--     * work_item.title        → idx_wi_title_trgm（部分索引 WHERE deleted_at IS NULL）
--     * work_item.description  → idx_wi_description_trgm（部分索引）
--   本迁移只补：app_user.username、app_user.email、project.key、
--              work_item.item_key（q 搜索 OR 的三支必须都有索引才能走 BitmapOr）。
--
-- 查询与索引的匹配要点:
--   * app_user.search 的邮箱分支写作 coalesce(email, '') ILIKE，因此必须建
--     同一表达式的索引；裸 email 列索引、lower(coalesce(email, '')) 都无法
--     被该查询命中（表达式必须与查询逐字一致）。
--   * pg_trgm 的固有限制：模式 '%kw%' 中关键字少于 3 个字符时提取不出
--     trigram，规划器会退回顺序扫描。
-- =============================================================================

-- V1 已创建；重复执行无副作用（trusted 扩展，普通库所有者亦可执行）。
CREATE EXTENSION IF NOT EXISTS pg_trgm;


-- =============================================================================
-- 1. app_user —— AppUserMapper.search
-- =============================================================================
-- username ILIKE '%kw%'；username_lower 的唯一 B-Tree 只服务等值查询，帮不上模糊匹配。
CREATE INDEX idx_app_user_username_trgm
    ON app_user USING gin (username gin_trgm_ops);
COMMENT ON INDEX idx_app_user_username_trgm IS
    '用户搜索：username ILIKE ''%kw%''（AppUserMapper.search）';

-- email 可空，查询写作 coalesce(email, '') ILIKE '%kw%'。
-- 表达式索引必须与查询表达式完全一致；不要改成裸 email 或 lower(...)。
CREATE INDEX idx_app_user_email_trgm
    ON app_user USING gin ((coalesce(email, '')) gin_trgm_ops);
COMMENT ON INDEX idx_app_user_email_trgm IS
    '用户搜索：coalesce(email, '''') ILIKE ''%kw%''（AppUserMapper.search）；表达式索引，勿改为裸列';


-- =============================================================================
-- 2. project —— ProjectMapper.search / countSearch
-- =============================================================================
-- key ILIKE '%kw%'；uk_project_key 是 B-Tree，模糊匹配用不上。
CREATE INDEX idx_project_key_trgm
    ON project USING gin (key gin_trgm_ops);
COMMENT ON INDEX idx_project_key_trgm IS
    '项目搜索：key ILIKE ''%kw%''（ProjectMapper.search / countSearch）';

-- project.name 的 trgm 索引已在 V3（idx_project_name_trgm），此处不重复。


-- =============================================================================
-- 3. work_item —— WorkItemSql.SEARCH_WHERE 的 q 搜索
-- =============================================================================
-- q 搜索是三支 OR：title / description / item_key。PostgreSQL 只有在 OR 的
-- 每一支都能生成索引路径时才会组合 BitmapOr；title / description 的 trgm 索引
-- 已在 V3，但 item_key 只有 B-Tree 唯一索引（等值/前缀可用，'%kw%' 用不上），
-- 导致整条 OR 无法走索引。这里补 item_key 的 trigram 索引。
-- 与 V3 一致使用部分索引（查询恒带 deleted_at IS NULL）。
CREATE INDEX idx_wi_item_key_trgm
    ON work_item USING gin (item_key gin_trgm_ops)
    WHERE deleted_at IS NULL;
COMMENT ON INDEX idx_wi_item_key_trgm IS
    '工作项 q 搜索：item_key ILIKE ''%kw%''（WorkItemSql.SEARCH_WHERE）；部分索引 WHERE deleted_at IS NULL';

