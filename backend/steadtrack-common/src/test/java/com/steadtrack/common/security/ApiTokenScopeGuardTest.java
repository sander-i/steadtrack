package com.steadtrack.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * {@link ApiTokenScopeGuard} 的路由 → scope 映射单测。
 *
 * <p>重点是「默认拒绝」与「读/写分离」：任何未登记的路由都必须 403。</p>
 */
class ApiTokenScopeGuardTest {

    private static Set<String> scopes(ApiTokenScope... values) {
        return Arrays.stream(values).map(ApiTokenScope::code).collect(Collectors.toSet());
    }

    private static final Set<String> ALL = scopes(ApiTokenScope.values());

    @Test
    void readProjectAllowedWithProjectRead() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects", scopes(ApiTokenScope.PROJECT_READ)))
                .isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/my-role",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
    }

    @Test
    void writeProjectRequiresProjectWrite() {
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects",
                scopes(ApiTokenScope.PROJECT_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/projects/PAY",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/archive",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/archive",
                scopes(ApiTokenScope.PROJECT_WRITE))).isFalse();
    }

    @Test
    void memberRoutesUseMemberScopes() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/members",
                scopes(ApiTokenScope.MEMBER_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/members",
                scopes(ApiTokenScope.MEMBER_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/members",
                scopes(ApiTokenScope.MEMBER_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("DELETE", "/api/v1/projects/PAY/members/3",
                scopes(ApiTokenScope.MEMBER_WRITE))).isTrue();
    }

    @Test
    void stateRoutesReadAsProjectAndWriteAsState() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/states",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/projects/PAY/states/1",
                scopes(ApiTokenScope.PROJECT_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/projects/PAY/states/1",
                scopes(ApiTokenScope.STATE_WRITE))).isTrue();
    }

    @Test
    void iterationRoutesSeparateReadAndWrite() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/iterations",
                scopes(ApiTokenScope.ITERATION_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/milestones",
                scopes(ApiTokenScope.ITERATION_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/milestones",
                scopes(ApiTokenScope.ITERATION_WRITE))).isTrue();
    }

    @Test
    void workItemRoutes() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/work-items",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/work-items/PAY-1",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/work-items",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/work-items",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/work-items/PAY-1",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("DELETE", "/api/v1/work-items/PAY-1",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/batch",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
    }

    @Test
    void commentRoutesUseCommentWriteForMutations() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/work-items/PAY-1/comments",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/PAY-1/comments",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/PAY-1/comments",
                scopes(ApiTokenScope.COMMENT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/comments/5",
                scopes(ApiTokenScope.COMMENT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("DELETE", "/api/v1/comments/5",
                scopes(ApiTokenScope.COMMENT_WRITE))).isTrue();
    }

    @Test
    void worklogRoutesRequireWorklogWrite() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/work-items/PAY-1/worklogs",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/PAY-1/worklogs",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/PAY-1/worklogs",
                scopes(ApiTokenScope.WORKLOG_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/worklogs/5",
                scopes(ApiTokenScope.WORKLOG_WRITE))).isTrue();
    }

    @Test
    void statsAreReadOnly() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/stats/monthly",
                scopes(ApiTokenScope.STATS_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/stats",
                scopes(ApiTokenScope.STATS_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/admin/stats/rebuild",
                ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/stats/export",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
    }

    @Test
    void meAndSearchRoutes() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/me/work-items",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/search?q=x",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/me", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/me/preferences", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PATCH", "/api/v1/me/password", ALL)).isFalse();
    }

    @Test
    void userManagementIsLimitedToInviteCandidates() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/users/invite-candidates",
                scopes(ApiTokenScope.MEMBER_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/users", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("DELETE", "/api/v1/users/3", ALL)).isFalse();
    }

    @Test
    void tokenAndAuthEndpointsAreNeverReachable() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/api-tokens", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/api-tokens", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/auth/logout", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/notifications", ALL)).isFalse();
    }

    @Test
    void unknownAndMalformedPathsAreDenied() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/actuator/health", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v2/projects", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", null, ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/whatever", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects", Set.of())).isFalse();
    }

    @Test
    void trailingSlashAndQueryStringAreNormalized() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/", scopes(ApiTokenScope.PROJECT_READ)))
                .isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/work-items?page=1",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/global/",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/global?t=1",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
    }

    @Test
    void globalAiConfigRoutesUseProjectScopes() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/global",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("HEAD", "/api/v1/ai-config/global/",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/global?x=1",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/global",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/ai-config/global",
                scopes(ApiTokenScope.PROJECT_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/ai-config/global",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/ai-config/global/",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/ai-config/global?x=1",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
    }

    @Test
    void unknownAiConfigSubpathsRemainDenied() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/foo", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/ai-config/foo", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-config/global/foo", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-config/global", ALL)).isFalse();
    }

    @Test
    void aiJobPoolRoutesSeparateReadAndWrite() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-jobs",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-jobs/",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-jobs/summary?projectKey=PAY",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("HEAD", "/api/v1/ai-jobs/42",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-jobs/42",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-jobs/42",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/ai-jobs/summary",
                scopes(ApiTokenScope.PROJECT_READ))).isFalse();

        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/cancel",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/cancel",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/retry",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/retry",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/takeover",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/takeover",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/approve-release",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/approve-release",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/approve-release",
                scopes(ApiTokenScope.PROJECT_WRITE))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/transfer",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/transfer",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/ai-jobs/42/transfer",
                scopes(ApiTokenScope.PROJECT_WRITE))).isFalse();
    }

    @Test
    void scopedAiPathsKeepExistingProjectAndWorkItemRules() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/ai-config",
                scopes(ApiTokenScope.PROJECT_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/projects/PAY/ai-config",
                scopes(ApiTokenScope.PROJECT_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/projects/PAY/ai-config",
                scopes(ApiTokenScope.PROJECT_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/work-items/PAY-1/ai-jobs",
                scopes(ApiTokenScope.WORKITEM_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/PAY-1/ai-jobs",
                scopes(ApiTokenScope.WORKITEM_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/work-items/PAY-1/ai-jobs",
                scopes(ApiTokenScope.WORKITEM_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/api-tokens", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/notifications/read", ALL)).isFalse();
    }

    @Test
    void integrationRoutesEnforceLeastPrivilege() {
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/integrations/plugins", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/integrations/plugins/reload", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/integrations/webhooks/github/gh-1", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/integrations/connections",
                scopes(ApiTokenScope.INTEGRATION_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/integrations/connections", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/integrations/connections/1/credential", ALL)).isFalse();
        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/integrations/connections/1/credential", ALL)).isFalse();

        assertThat(ApiTokenScopeGuard.allows("GET", "/api/v1/projects/PAY/integrations/bindings",
                scopes(ApiTokenScope.INTEGRATION_READ))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/integrations/bindings",
                scopes(ApiTokenScope.INTEGRATION_READ))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/integrations/bindings",
                scopes(ApiTokenScope.INTEGRATION_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("PUT", "/api/v1/projects/PAY/integrations/cicd-policies",
                scopes(ApiTokenScope.INTEGRATION_WRITE))).isTrue();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/integrations/cicd-builds",
                scopes(ApiTokenScope.INTEGRATION_WRITE))).isFalse();
        assertThat(ApiTokenScopeGuard.allows("POST", "/api/v1/projects/PAY/integrations/cicd-builds",
                scopes(ApiTokenScope.CICD_TRIGGER))).isTrue();
    }
}
