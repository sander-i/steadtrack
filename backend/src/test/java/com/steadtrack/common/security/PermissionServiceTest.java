package com.steadtrack.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * {@link PermissionService} 纯单元测试：登录态、系统管理员短路、角色能力、非成员。
 */
class PermissionServiceTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void anonymousUserHasNothing() {
        StubRolePort port = new StubRolePort(ProjectRole.OWNER);
        PermissionService service = new PermissionService(port);

        assertThat(service.has("PAY", ProjectPermission.VIEW)).isFalse();
        assertThat(service.isMember("PAY")).isFalse();
        assertThat(port.calls).isZero();
    }

    @Test
    void systemAdminShortCircuitsAllPermissions() {
        StubRolePort port = new StubRolePort(null);
        PermissionService service = new PermissionService(port);
        authenticate(7L, true);

        assertThat(service.has("PAY", ProjectPermission.MANAGE_PROJECT)).isTrue();
        assertThat(service.has("PAY", ProjectPermission.CONFIG_STATE)).isTrue();
        assertThat(service.isMember("PAY")).isTrue();
        // 系统管理员不查 project_member
        assertThat(port.calls).isZero();
    }

    @Test
    void memberRoleUsesPermissionSet() {
        StubRolePort port = new StubRolePort(ProjectRole.MEMBER);
        PermissionService service = new PermissionService(port);
        authenticate(9L, false);

        assertThat(service.has("PAY", ProjectPermission.VIEW)).isTrue();
        assertThat(service.has("PAY", ProjectPermission.CREATE_ITEM)).isTrue();
        assertThat(service.has("PAY", ProjectPermission.EDIT_OWN)).isTrue();
        assertThat(service.has("PAY", ProjectPermission.EXPORT)).isTrue();
        assertThat(service.has("PAY", ProjectPermission.MANAGE_PROJECT)).isFalse();
        assertThat(service.has("PAY", ProjectPermission.CONFIG_STATE)).isFalse();
        assertThat(service.isMember("PAY")).isTrue();
    }

    @Test
    void nonMemberHasNoPermissionAndIsNotMember() {
        StubRolePort port = new StubRolePort(null);
        PermissionService service = new PermissionService(port);
        authenticate(11L, false);

        assertThat(service.has("PAY", ProjectPermission.VIEW)).isFalse();
        assertThat(service.isMember("PAY")).isFalse();
        assertThat(port.lastKey).isEqualTo("PAY");
        assertThat(port.lastUserId).isEqualTo(11L);
    }

    private static void authenticate(long userId, boolean systemAdmin) {
        SteadTrackPrincipal principal = new SteadTrackPrincipal(userId, "user" + userId, systemAdmin);
        List<SimpleGrantedAuthority> authorities = systemAdmin
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"),
                        new SimpleGrantedAuthority("ROLE_SYS_ADMIN"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, authorities));
    }

    /** 记录调用参数的桩实现。 */
    private static final class StubRolePort implements ProjectRolePort {

        private final ProjectRole role;
        private int calls;
        private String lastKey;
        private long lastUserId;

        private StubRolePort(ProjectRole role) {
            this.role = role;
        }

        @Override
        public ProjectRole roleOf(String projectKey, long userId) {
            calls++;
            lastKey = projectKey;
            lastUserId = userId;
            return role;
        }
    }
}
