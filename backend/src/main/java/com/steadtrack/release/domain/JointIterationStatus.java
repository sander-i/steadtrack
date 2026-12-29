// SPDX-License-Identifier: MIT
package com.steadtrack.release.domain;

import java.util.Locale;

/**
 * 联合迭代集容器层状态机枚举。
 *
 * <p>流转主路径：{@code DRAFT -> ACTIVE -> FROZEN -> QUEUED -> PUBLISHING -> PUBLISHED -> ROLLED_BACK}；
 * 非终态（{@code PUBLISHING} 除外）支持流转至 {@code CANCELED}。</p>
 */
public enum JointIterationStatus {

    /** 草稿：初始编排阶段，尚未触发预检或未锁定基线。 */
    DRAFT("草稿"),

    /** 活跃处理中：预检、冲突解决或验证进行中，或等待新版本流转。 */
    ACTIVE("进行中"),

    /** 已审批冻结：绑定指定 {@code frozenRevision}，内容不可变，可进入或退出发布队列。 */
    FROZEN("已冻结"),

    /** 排队中：已在目标分支串行发布队列等待获取发布锁。 */
    QUEUED("排队发布中"),

    /** 发布中：已持有目标分支排他发布锁，正在执行树哈希断言与原子合入。 */
    PUBLISHING("发布中"),

    /** 已发布：已成功合入目标基线并生成发布快照（终态，仅支持整体回滚）。 */
    PUBLISHED("已发布"),

    /** 已整体回滚：已通过发布快照完成制品回切或代码整体 revert（终态）。 */
    ROLLED_BACK("已回滚"),

    /** 已取消：人为取消并释放全部成员排他所有权（终态）。 */
    CANCELED("已取消");

    private final String label;

    JointIterationStatus(String label) {
        this.label = label;
    }

    /**
     * 获取中文展示名称。
     *
     * @return 中文状态标签
     */
    public String label() {
        return label;
    }

    /**
     * 是否为活跃（非终态）状态，活跃状态仍持有成员工作项排他所有权。
     *
     * @return {@code true} 表示活跃
     */
    public boolean isActive() {
        return this != PUBLISHED && this != ROLLED_BACK && this != CANCELED;
    }

    /**
     * 是否为终态。
     *
     * @return {@code true} 表示终态
     */
    public boolean isTerminal() {
        return !isActive();
    }

    /**
     * 是否允许变更成员列表、基线或解决提交（{@code PUBLISHING} 及终态禁止修改）。
     *
     * @return {@code true} 表示可变更生成新版本
     */
    public boolean allowsManifestMutation() {
        return this == DRAFT || this == ACTIVE || this == FROZEN || this == QUEUED;
    }

    /**
     * 安全解析状态字符串（忽略大小写与首尾空白）。
     *
     * @param raw 原始字符串
     * @return 对应枚举，非法或空时返回 {@code null}
     */
    public static JointIterationStatus parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
