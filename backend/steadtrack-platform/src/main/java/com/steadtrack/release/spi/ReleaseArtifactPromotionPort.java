// SPDX-License-Identifier: MIT
package com.steadtrack.release.spi;

/**
 * 发布制品晋升端口：按 Build Once / Promote Anywhere 语义将已验证的构建产物
 * 晋升到目标环境，并返回不可变生产制品引用与部署回执。
 *
 * <p>发布编排层在未配置实现或调用失败时必须 fail closed，不得将发布标记为成功。</p>
 */
public interface ReleaseArtifactPromotionPort {

    /**
     * 将构建产物晋升到目标环境。
     *
     * @param request 晋升请求
     * @return 晋升结果（生产制品引用与部署回执）
     */
    PromotionResult promote(PromotionRequest request);

    /**
     * 制品晋升请求。
     *
     * @param artifactRef 构建产物引用（仅构建阶段生成，未经篡改）
     * @param releaseTag 发布标签
     * @param releaseCommitSha 发布提交 SHA
     * @param targetEnvironment 目标环境标识
     */
    record PromotionRequest(
            String artifactRef,
            String releaseTag,
            String releaseCommitSha,
            String targetEnvironment) {
    }

    /**
     * 制品晋升结果。
     *
     * @param promotedArtifactRef 不可变生产制品引用
     * @param deploymentReceipt 部署回执
     */
    record PromotionResult(
            String promotedArtifactRef,
            String deploymentReceipt) {
    }
}
