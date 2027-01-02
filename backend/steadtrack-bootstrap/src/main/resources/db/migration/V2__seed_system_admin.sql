-- =============================================================================
-- SteadTrack 项目管理服务 —— 初始系统管理员
-- 文件: V2__seed_system_admin.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 对齐上游: docs/2026-12-06-SteadTrack-架构设计.md §8.4
--   * 管理员密码哈希**不写死**，由 Flyway placeholder 注入环境变量。
--   * 若环境变量缺失，迁移失败并阻止启动（有意 fail-fast）。
--
-- 配置（application.yml）:
--   spring.flyway.placeholders.admin_password_hash 取自环境变量 STEADTRACK_ADMIN_PASSWORD_HASH。
--   （此处刻意不写 Flyway 占位符语法：Flyway 会对注释做占位符替换，注释里出现占位符
--     而变量未提供时会直接报「No value provided for placeholder」导致迁移失败。）
--
-- 首次部署由运维生成哈希并注入:
--   htpasswd -bnBC 12 "" '初始密码' | tr -d ':\n' | sed 's/$2y/$2a/'
--   然后 export STEADTRACK_ADMIN_PASSWORD_HASH='$2a$12$...'
--
-- 本地开发可用默认占位（仅在未设置环境变量时生效，生产禁止）:
--   STEADTRACK_ADMIN_PASSWORD_HASH='$2a$10$...'（见下方注释中的开发用哈希）
--
-- 开发用哈希（明文 Admin@12345，仅供本地）:
--   $2a$10$JirQAzj0liXHg7K7U6Rob.sx3GSgNGu3VMa4439dAxI1/wj.9oJe.
-- =============================================================================

INSERT INTO app_user (username, username_lower, password_hash, display_name, email, status, system_admin)
VALUES (
    'admin',
    'admin',
    '${admin_password_hash}',
    '系统管理员',
    'admin@steadtrack.local',
    'ACTIVE',
    true
)
ON CONFLICT (username_lower) DO NOTHING;


-- -----------------------------------------------------------------------------
-- 示例项目与默认状态（开发/演示用；生产可删本节）
--   4 个类别各一个状态，满足 FR-PROJ-03「每项目至少 1 个 done」。
-- -----------------------------------------------------------------------------
DO $$
DECLARE
    v_admin_id   bigint;
    v_project_id bigint;
BEGIN
    SELECT id INTO v_admin_id FROM app_user WHERE username_lower = 'admin' LIMIT 1;
    IF v_admin_id IS NULL THEN
        RAISE NOTICE '未找到 admin 用户，跳过示例项目初始化';
        RETURN;
    END IF;

    SELECT id INTO v_project_id FROM project WHERE key = 'DEMO' AND deleted_at IS NULL;
    IF v_project_id IS NULL THEN
        INSERT INTO project (key, name, description, owner_id, status, seq_counter)
        VALUES ('DEMO', '示例项目', '用于演示与验收的示例项目，可删除', v_admin_id, 'ACTIVE', 0)
        RETURNING id INTO v_project_id;
    END IF;

    INSERT INTO project_member (project_id, user_id, role)
    VALUES (v_project_id, v_admin_id, 'OWNER')
    ON CONFLICT (project_id, user_id) DO NOTHING;

    IF NOT EXISTS (SELECT 1 FROM workflow_state WHERE project_id = v_project_id) THEN
        INSERT INTO workflow_state (project_id, name, category, sort, active)
        VALUES
            (v_project_id, '待办',   'todo',     10, true),
            (v_project_id, '进行中', 'doing',    20, true),
            (v_project_id, '已完成', 'done',     30, true),
            (v_project_id, '已取消', 'canceled', 40, true);
    END IF;
END;
$$;


-- -----------------------------------------------------------------------------
-- 校验（手工执行）
-- -----------------------------------------------------------------------------
-- SELECT id, username, display_name, status, system_admin FROM app_user WHERE username_lower = 'admin';
-- SELECT p.key, ws.name, ws.category, ws.sort FROM project p JOIN workflow_state ws ON ws.project_id = p.id
--  WHERE p.key = 'DEMO' ORDER BY ws.sort;
