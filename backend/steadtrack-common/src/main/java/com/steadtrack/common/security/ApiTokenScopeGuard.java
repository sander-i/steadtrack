// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.util.Set;

/**
 * API 令牌的接口级权限判定：把「HTTP 方法 + 路径」映射到 {@link ApiTokenScope}。
 *
 * <p>只对 API 令牌生效；JWT 会话不经过这里（会话本身已具备全部界面能力）。
 * 默认拒绝：未登记的路由一律 403（2013），新增接口必须同步在此登记 scope，
 * 避免「新接口默认对令牌开放」。</p>
 *
 * <p>与项目权限的关系：scope 通过后，接口自身的 {@code @PreAuthorize("@perm.has(...)")}
 * 仍按令牌所属用户的角色判定，二者同时满足才放行。</p>
 */
public final class ApiTokenScopeGuard {

    private static final String API_PREFIX = "/api/v1";

    private ApiTokenScopeGuard() {
    }

    /**
     * @param method      HTTP 方法
     * @param requestUri  请求 URI（可含查询串，本方法自行截断）
     * @param scopes      令牌授予的权限码
     * @return 是否允许该请求
     */
    public static boolean allows(String method, String requestUri, Set<String> scopes) {
        String path = apiPath(requestUri);
        if (path == null || scopes == null || scopes.isEmpty()) {
            return false;
        }
        boolean read = isRead(method);

        // 令牌永远不可达：认证、令牌管理、通知、个人资料与偏好（防止令牌自我提权或改密）
        if (isUnder(path, "/auth") || isUnder(path, "/api-tokens")
                || isUnder(path, "/notifications")
                || isUnder(path, "/me/preferences") || isUnder(path, "/me/password")
                || path.equals("/me")) {
            return false;
        }

        if (isUnder(path, "/me/activity") || path.equals("/me/summary")
                || isUnder(path, "/me/work-items")) {
            return read && has(scopes, ApiTokenScope.WORKITEM_READ);
        }
        // 用户管理仅开放「邀请候选」读取，其余（建号/停用/删除）属于系统管理
        if (isUnder(path, "/users")) {
            return read && path.endsWith("/invite-candidates")
                    && has(scopes, ApiTokenScope.MEMBER_READ);
        }
        if (isUnder(path, "/stats") || isUnder(path, "/admin/stats")) {
            // 统计重建是管理动作，令牌不可触发
            return read && has(scopes, ApiTokenScope.STATS_READ);
        }
        if (path.equals("/search")) {
            return read && has(scopes, ApiTokenScope.WORKITEM_READ);
        }
        // 全局 AI 自动化配置：仅开放顶层 GET/PUT /ai-config/global；其余路径与方法保持拒绝。
        if (path.equals("/ai-config/global")) {
            if (read) {
                return has(scopes, ApiTokenScope.PROJECT_READ);
            }
            return "PUT".equalsIgnoreCase(method)
                    && has(scopes, ApiTokenScope.PROJECT_WRITE);
        }
        // 跨项目 AI 任务池及子路径：只读查询要求 WORKITEM_READ，写操作要求 WORKITEM_WRITE。
        if (isUnder(path, "/ai-jobs")) {
            return read
                    ? has(scopes, ApiTokenScope.WORKITEM_READ)
                    : has(scopes, ApiTokenScope.WORKITEM_WRITE);
        }
        // 集成治理接口：插件、Webhook、凭据与连接写操作对 PAT 永久关闭；仅开放连接只读查询。
        if (isUnder(path, "/integrations")) {
            if (isUnder(path, "/integrations/plugins")
                    || isUnder(path, "/integrations/webhooks")) {
                return false;
            }
            if (isUnder(path, "/integrations/connections")) {
                return read && !path.contains("/credential")
                        && has(scopes, ApiTokenScope.INTEGRATION_READ);
            }
            return false;
        }
        if (isUnder(path, "/projects")) {
            return allowsProject(path, read, scopes);
        }
        if (isUnder(path, "/work-items")) {
            return allowsWorkItem(path, read, scopes);
        }
        if (isUnder(path, "/comments")) {
            return !read && has(scopes, ApiTokenScope.COMMENT_WRITE);
        }
        if (isUnder(path, "/worklogs")) {
            return !read && has(scopes, ApiTokenScope.WORKLOG_WRITE);
        }
        return false;
    }

    private static boolean allowsProject(String path, boolean read, Set<String> scopes) {
        String rest = path.substring("/projects".length());
        if (rest.isEmpty()) {
            return read
                    ? has(scopes, ApiTokenScope.PROJECT_READ)
                    : has(scopes, ApiTokenScope.PROJECT_WRITE);
        }
        String[] segments = rest.split("/");
        // "/projects/{key}" → ["", "{key}"]
        if (segments.length <= 2) {
            return read
                    ? has(scopes, ApiTokenScope.PROJECT_READ)
                    : has(scopes, ApiTokenScope.PROJECT_WRITE);
        }
        String section = segments[2];
        return switch (section) {
            case "members" -> read
                    ? has(scopes, ApiTokenScope.MEMBER_READ)
                    : has(scopes, ApiTokenScope.MEMBER_WRITE);
            case "states" -> read
                    ? has(scopes, ApiTokenScope.PROJECT_READ)
                    : has(scopes, ApiTokenScope.STATE_WRITE);
            case "iterations", "milestones" -> read
                    ? has(scopes, ApiTokenScope.ITERATION_READ)
                    : has(scopes, ApiTokenScope.ITERATION_WRITE);
            case "work-items", "board", "activity" -> read
                    ? has(scopes, ApiTokenScope.WORKITEM_READ)
                    : has(scopes, ApiTokenScope.WORKITEM_WRITE);
            case "my-role" -> read && has(scopes, ApiTokenScope.PROJECT_READ);
            case "verification-stats" -> read && has(scopes, ApiTokenScope.STATS_READ);
            case "stats" -> read && has(scopes, ApiTokenScope.STATS_READ);
            case "archive" -> !read && has(scopes, ApiTokenScope.PROJECT_WRITE);
            case "integrations" -> allowsProjectIntegrations(segments, read, scopes);
            default -> read
                    ? has(scopes, ApiTokenScope.PROJECT_READ)
                    : has(scopes, ApiTokenScope.PROJECT_WRITE);
        };
    }

    private static boolean allowsProjectIntegrations(String[] segments, boolean read, Set<String> scopes) {
        if (segments.length < 4) {
            return false;
        }
        return switch (segments[3]) {
            case "bindings", "cicd-policies" -> read
                    ? has(scopes, ApiTokenScope.INTEGRATION_READ)
                    : has(scopes, ApiTokenScope.INTEGRATION_WRITE);
            case "cicd-builds" -> !read && has(scopes, ApiTokenScope.CICD_TRIGGER);
            default -> false;
        };
    }

    private static boolean allowsWorkItem(String path, boolean read, Set<String> scopes) {
        if (path.contains("/comments")) {
            return read
                    ? has(scopes, ApiTokenScope.WORKITEM_READ)
                    : has(scopes, ApiTokenScope.COMMENT_WRITE);
        }
        if (path.contains("/worklogs")) {
            return read
                    ? has(scopes, ApiTokenScope.WORKITEM_READ)
                    : has(scopes, ApiTokenScope.WORKLOG_WRITE);
        }
        return read
                ? has(scopes, ApiTokenScope.WORKITEM_READ)
                : has(scopes, ApiTokenScope.WORKITEM_WRITE);
    }

    private static boolean isRead(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
    }

    private static boolean has(Set<String> scopes, ApiTokenScope scope) {
        return scopes.contains(scope.code());
    }

    private static boolean isUnder(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /**
     * 去掉 {@code /api/v1} 前缀与查询串；不在 API 空间内返回 {@code null}。
     */
    private static String apiPath(String requestUri) {
        if (requestUri == null) {
            return null;
        }
        int query = requestUri.indexOf('?');
        String path = query >= 0 ? requestUri.substring(0, query) : requestUri;
        if (!path.startsWith(API_PREFIX + "/")) {
            return null;
        }
        String trimmed = path.substring(API_PREFIX.length());
        // 去掉末尾斜杠（保留根 "/"）
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
