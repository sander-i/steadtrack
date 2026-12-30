-- =============================================================================
-- SteadTrack 项目管理服务 —— Agent API 令牌（PAT）
-- 文件: V11__api_token.sql
-- 目标库: PostgreSQL 16
-- 前置: V1__baseline.sql
--
-- 设计要点:
--   * 令牌用于 Agent / 脚本以「所属用户」身份调用 REST API；权限由 scopes 收紧，
--     项目内权限仍按 token 所属用户的角色判定（PAT 不能越权成别人）。
--   * 明文只在创建响应中出现一次；库中只存 SHA-256 哈希，展示用 token_prefix。
--   * 吊销即 revoked_at 非空，鉴权查询直接过滤；物理行保留供审计。
--   * 令牌不能管理令牌（/api/v1/api-tokens 仅 JWT 会话可访问）、不能走 /auth。
-- =============================================================================

CREATE TABLE api_token (
    id           uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      bigint      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    name         varchar(64) NOT NULL,
    token_hash   char(64)    NOT NULL,
    token_prefix varchar(32) NOT NULL,
    scopes       text[]      NOT NULL,
    expires_at   timestamptz,
    last_used_at timestamptz,
    revoked_at   timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_api_token_scopes_nonempty CHECK (cardinality(scopes) > 0)
);

COMMENT ON TABLE  api_token              IS 'Agent API 令牌（Personal Access Token）；只存哈希，明文仅创建时返回一次';
COMMENT ON COLUMN api_token.id           IS '主键（UUID）';
COMMENT ON COLUMN api_token.user_id      IS '所属用户；令牌继承该用户的项目角色权限';
COMMENT ON COLUMN api_token.name         IS '用途名称（如「CI Agent」）';
COMMENT ON COLUMN api_token.token_hash   IS '完整令牌的 SHA-256 十六进制';
COMMENT ON COLUMN api_token.token_prefix IS '展示前缀（steadtrack_pat_ + 前 6 位随机串）';
COMMENT ON COLUMN api_token.scopes       IS '允许的 API 权限范围码，如 workitem:write';
COMMENT ON COLUMN api_token.expires_at   IS '过期时间；NULL 表示不过期（创建接口默认 90 天）';
COMMENT ON COLUMN api_token.last_used_at IS '最近使用时间（5 分钟节流写入）';
COMMENT ON COLUMN api_token.revoked_at   IS '吊销时间；非空即失效';

CREATE UNIQUE INDEX uk_api_token_hash ON api_token (token_hash);
CREATE INDEX idx_api_token_user ON api_token (user_id);
