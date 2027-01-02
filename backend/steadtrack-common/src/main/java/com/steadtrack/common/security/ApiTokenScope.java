// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import java.util.Arrays;
import java.util.Optional;

/**
 * Agent API 令牌的权限范围（scope）。
 *
 * <p>scope 只限制「令牌能触达哪类接口」；接口内部的项目权限仍按令牌所属用户的
 * 项目角色判定（{@link PermissionService}），两者是「与」的关系。</p>
 */
public enum ApiTokenScope {

    PROJECT_READ("project:read", "查看项目"),
    PROJECT_WRITE("project:write", "创建 / 修改 / 归档项目"),
    MEMBER_READ("member:read", "查看成员与候选用户"),
    MEMBER_WRITE("member:write", "邀请 / 移除 / 调整成员"),
    STATE_WRITE("state:write", "配置工作流状态"),
    WORKITEM_READ("workitem:read", "查看工作项、评论、活动与工时"),
    WORKITEM_WRITE("workitem:write", "新建 / 修改 / 删除 / 恢复工作项"),
    COMMENT_WRITE("comment:write", "发表 / 修改 / 删除评论"),
    ITERATION_READ("iteration:read", "查看迭代与里程碑"),
    ITERATION_WRITE("iteration:write", "管理迭代与里程碑"),
    WORKLOG_WRITE("worklog:write", "登记 / 修改 / 删除工时"),
    STATS_READ("stats:read", "查看统计报表"),
    INTEGRATION_READ("integration:read", "查看集成连接、绑定与触发策略"),
    INTEGRATION_WRITE("integration:write", "管理项目集成绑定与触发策略"),
    CICD_TRIGGER("cicd:trigger", "触发 CI/CD 构建");

    private final String code;
    private final String label;

    ApiTokenScope(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    /**
     * 按权限码查找；未知码返回空。
     */
    public static Optional<ApiTokenScope> fromCode(String code) {
        return Arrays.stream(values()).filter(scope -> scope.code.equals(code)).findFirst();
    }
}
