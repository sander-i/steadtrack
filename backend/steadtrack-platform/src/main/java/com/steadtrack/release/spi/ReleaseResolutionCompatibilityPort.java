// SPDX-License-Identifier: MIT
package com.steadtrack.release.spi;

import java.util.List;

/**
 * 冲突解决兼容性探测端口：只读评估已解决成员的 {@code effective_sha} 能否干净合入新基线提交。
 *
 * <p>实现方必须只读，不得创建分支/提交、合并或触发发布。未配置实现或调用异常时，
 * 编排层按保守策略将已解决成员重置回 {@code source_sha}。</p>
 */
public interface ReleaseResolutionCompatibilityPort {

    /**
     * 探测单个成员冲突解决提交与新基线的兼容性。
     *
     * @param request 探测请求
     * @return 探测结果
     */
    CompatibilityResult checkCompatibility(CompatibilityRequest request);

    /**
     * 兼容性探测请求。
     *
     * @param projectId 项目 ID
     * @param baseSha 新基线提交 SHA
     * @param effectiveSha 成员已解决提交 SHA
     * @param sourceFiles 成员涉及的源文件列表
     * @param mergeOrder 成员合并顺序
     */
    record CompatibilityRequest(
            long projectId,
            String baseSha,
            String effectiveSha,
            List<String> sourceFiles,
            int mergeOrder) {
    }

    /**
     * 兼容性判定状态。
     */
    enum CompatibilityStatus {
        /** 可干净合入新基线 */
        COMPATIBLE,
        /** 无法干净合入（存在冲突） */
        INCOMPATIBLE,
        /** 无法判定或调用失败，编排层按保守策略重置 */
        UNKNOWN
    }

    /**
     * 兼容性探测结果。
     *
     * @param status 判定状态
     * @param detail 判定说明（不得包含令牌、证书内容等敏感信息）
     */
    record CompatibilityResult(CompatibilityStatus status, String detail) {
    }
}
