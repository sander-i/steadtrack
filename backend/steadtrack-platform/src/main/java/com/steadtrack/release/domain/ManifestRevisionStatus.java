// SPDX-License-Identifier: MIT
package com.steadtrack.release.domain;

import java.util.Locale;

/**
 * 不可变清单版本（Manifest Revision）状态机枚举。
 *
 * <p>每个 Revision 独立且只向前推进；任意成员变动、冲突回填或基线刷新都会将旧版本置为
 * {@link #SUPERSEDED} 并创建新 Revision。</p>
 */
public enum ManifestRevisionStatus {

    /** 已创建：刚生成清单快照，等待发起 L1/L2 预检。 */
    CREATED("已创建"),

    /** 预检中：正在执行只读链式 {@code git merge-tree} 与语义影响分析。 */
    PRECHECKING("预检中"),

    /** 存在冲突：L1 预检发现阻断性冲突，需在独立解决分支处理。 */
    CONFLICT("存在冲突"),

    /** 冲突解决中：已派发 AI 或登记人工在 {@code resolve/<ji>/<itemKey>/r<rev>} 解决冲突。 */
    RESOLVING("解决冲突中"),

    /** 构建集成分支中：正在从干净 {@code baseSha} 派生只读 {@code integration/<ji>/r<rev>} 并创建 MR。 */
    BUILDING("构建集成中"),

    /** 验证中：正在执行 CI、不可变制品构建及预发环境验证。 */
    VALIDATING("验证中"),

    /** 验证失败：CI 或预发验收未通过，可重验或剔除阻塞成员生成新版本。 */
    VALIDATION_FAILED("验证失败"),

    /** 就绪：全部校验与测试通过，等待按风险门禁审批冻结。 */
    READY("已就绪"),

    /** 已冻结：已通过审批并锁定清单内容，等待排队发布。 */
    FROZEN("已冻结"),

    /** 已发布：本版本清单已成功原子合入基线（终态）。 */
    PUBLISHED("已发布"),

    /** 已取代：因成员调整、基线漂移或冲突解决回填，已被新版本号取代并永久留档（终态）。 */
    SUPERSEDED("已被取代");

    private final String label;

    ManifestRevisionStatus(String label) {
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
     * 是否为不可继续推进的终态。
     *
     * @return {@code true} 表示已发布或已被取代
     */
    public boolean isTerminal() {
        return this == PUBLISHED || this == SUPERSEDED;
    }

    /**
     * 是否允许直接进入审批冻结阶段。
     *
     * @return {@code true} 表示当前为 {@link #READY}
     */
    public boolean isFreezable() {
        return this == READY;
    }

    /**
     * 安全解析版本状态字符串。
     *
     * @param raw 原始字符串
     * @return 对应枚举，非法或空时返回 {@code null}
     */
    public static ManifestRevisionStatus parse(String raw) {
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
