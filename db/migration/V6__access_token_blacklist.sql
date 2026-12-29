-- =============================================================================
-- SteadTrack 项目管理服务 —— access token 立即吊销
-- 文件: V6__access_token_blacklist.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 依据: docs/2026-12-06-SteadTrack-评审决策记录.md D-06
--   「登出后 access token 必须立即失效」。
--
-- 方案:
--   * access JWT 必带 jti（UUID）与 exp。
--   * 登出时把 jti 写入黑名单，JwtAuthenticationFilter 每请求点查一次。
--   * 清理任务删除已过期条目（过期后 JWT 自身已失效，黑名单无需保留）。
--   * 全设备下线（改密、停用）用 app_user.token_epoch：JWT 带 epoch，
--     与库中不一致即失效，避免枚举无状态 token。
--
-- 代价（已知）:
--   每请求一次主键点查（< 1 ms）。不做应用层缓存 —— 缓存会让「立即失效」
--   退化为「缓存期内仍有效」。
-- =============================================================================

CREATE TABLE access_token_blacklist (
    jti         uuid        PRIMARY KEY,
    user_id     bigint      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    expires_at  timestamptz NOT NULL,
    revoked_at  timestamptz NOT NULL DEFAULT now(),
    reason      varchar(32) NOT NULL DEFAULT 'LOGOUT',
    CONSTRAINT ck_atb_reason CHECK (reason IN ('LOGOUT', 'PASSWORD_CHANGED', 'ADMIN', 'SECURITY'))
);

COMMENT ON TABLE  access_token_blacklist            IS '已吊销但尚未过期的 access token（评审决策 D-06）；过期后由清理任务删除';
COMMENT ON COLUMN access_token_blacklist.jti        IS 'JWT 的 jti（UUID），主键';
COMMENT ON COLUMN access_token_blacklist.user_id    IS '所属用户';
COMMENT ON COLUMN access_token_blacklist.expires_at IS '该 JWT 的原过期时间；过期后本行可删';
COMMENT ON COLUMN access_token_blacklist.revoked_at IS '吊销时间';
COMMENT ON COLUMN access_token_blacklist.reason     IS '吊销原因：LOGOUT / PASSWORD_CHANGED / ADMIN / SECURITY';

-- 清理任务扫描用
CREATE INDEX idx_atb_expires ON access_token_blacklist (expires_at);
-- 全设备下线时按用户批量吊销
CREATE INDEX idx_atb_user    ON access_token_blacklist (user_id);

-- 清理：每日 03:20 Asia/Shanghai
--   DELETE FROM access_token_blacklist WHERE expires_at < now() - interval '1 day';


-- =============================================================================
-- 用户级令牌纪元：改密 / 停用 / 强制下线时递增，使所有已签发 access token 失效
-- =============================================================================
ALTER TABLE app_user
    ADD COLUMN token_epoch int NOT NULL DEFAULT 0;

COMMENT ON COLUMN app_user.token_epoch IS '令牌纪元，评审决策 D-06；递增后该用户所有已签发 access token 立即失效（JWT 的 epoch 声明须与库值一致）';
