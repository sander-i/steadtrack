package com.steadtrack.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 四角色 × 能力矩阵（需求 §5 表格，架构设计 §5.2.1）。
 *
 * <p>纯单元测试，不启动 Spring 上下文。</p>
 */
class PermissionMatrixTest {

    /**
     * 期望矩阵：每行 = 角色 + 能力 + 是否允许。
     *
     * <p>需求 §5：管理员与项目负责人的能力列完全相同；成员可建任务、改自己的任务、导出；
     * 只读仅查看与导出。</p>
     */
    static Stream<Arguments> matrix() {
        return Stream.of(
                // ADMIN：全部
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.VIEW, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.CREATE_ITEM, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.EDIT_ANY, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.EDIT_OWN, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.VERIFY_ITEM, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.DELETE_ITEM, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.MANAGE_PROJECT, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.MANAGE_MEMBER, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.CONFIG_STATE, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.MANAGE_ITERATION, true),
                Arguments.of(ProjectRole.ADMIN, ProjectPermission.EXPORT, true),

                // OWNER：除系统管理外与 ADMIN 同权
                Arguments.of(ProjectRole.OWNER, ProjectPermission.VIEW, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.CREATE_ITEM, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.EDIT_ANY, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.EDIT_OWN, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.VERIFY_ITEM, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.DELETE_ITEM, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.MANAGE_PROJECT, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.MANAGE_MEMBER, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.CONFIG_STATE, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.MANAGE_ITERATION, true),
                Arguments.of(ProjectRole.OWNER, ProjectPermission.EXPORT, true),

                // MEMBER：查看、建任务、改自己的任务、导出
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.VIEW, true),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.CREATE_ITEM, true),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.EDIT_ANY, false),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.EDIT_OWN, true),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.VERIFY_ITEM, true),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.DELETE_ITEM, false),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.MANAGE_PROJECT, false),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.MANAGE_MEMBER, false),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.CONFIG_STATE, false),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.MANAGE_ITERATION, false),
                Arguments.of(ProjectRole.MEMBER, ProjectPermission.EXPORT, true),

                // VIEWER：查看、导出
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.VIEW, true),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.CREATE_ITEM, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.EDIT_ANY, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.EDIT_OWN, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.VERIFY_ITEM, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.DELETE_ITEM, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.MANAGE_PROJECT, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.MANAGE_MEMBER, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.CONFIG_STATE, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.MANAGE_ITERATION, false),
                Arguments.of(ProjectRole.VIEWER, ProjectPermission.EXPORT, true));
    }

    @ParameterizedTest(name = "{0} allows {1} = {2}")
    @MethodSource("matrix")
    void roleAllowsMatchesRequirementTable(ProjectRole role, ProjectPermission permission,
            boolean expected) {
        assertThat(role.allows(permission)).isEqualTo(expected);
    }

    @Test
    void nullPermissionIsDenied() {
        for (ProjectRole role : ProjectRole.values()) {
            assertThat(role.allows(null)).isFalse();
        }
    }
}
