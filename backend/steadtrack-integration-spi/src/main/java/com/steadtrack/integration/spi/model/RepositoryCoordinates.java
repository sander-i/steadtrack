package com.steadtrack.integration.spi.model;

/**
 * 源码仓库定位坐标。
 *
 * @param externalId 外部平台仓库唯一标识
 * @param fullPath 仓库完整路径（例如 {@code "org/repo"}）
 * @param repositoryUrl 仓库访问地址
 * @param defaultBranch 默认分支名称
 */
public record RepositoryCoordinates(
        String externalId,
        String fullPath,
        String repositoryUrl,
        String defaultBranch
) {
}
