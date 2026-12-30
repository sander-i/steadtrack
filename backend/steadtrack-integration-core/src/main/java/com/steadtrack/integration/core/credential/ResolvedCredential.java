package com.steadtrack.integration.core.credential;

/**
 * 宿主边界内解析得到的出站凭据与连接元数据。
 *
 * <p>仅允许在宿主 {@code credential}/{@code http} 治理层内部短暂持有，严禁透传至插件或写入日志、异常消息。</p>
 *
 * @param authType 认证类型（如 {@code PAT}、{@code BASIC_API_TOKEN}、{@code OAUTH2_REFRESH}、{@code GITHUB_APP_INSTALLATION}、{@code NONE}）
 * @param baseUrl 上游基准 URL
 * @param tlsCaCertPath 可选的自定义 PEM CA 证书路径
 * @param primarySecret 主凭据明文（令牌或密码）
 * @param username Basic 认证用户名，可为 {@code null}
 * @param headerName 自定义认证请求头名（如 {@code PRIVATE-TOKEN}），可为 {@code null}
 * @param headerPrefix 自定义认证头值前缀（如 {@code Bearer}），可为 {@code null}
 * @param connectionId 连接主键 ID
 * @param vendor 提供方厂商标识
 * @param domain 提供方领域标识
 */
public record ResolvedCredential(
        String authType,
        String baseUrl,
        String tlsCaCertPath,
        String primarySecret,
        String username,
        String headerName,
        String headerPrefix,
        Long connectionId,
        String vendor,
        String domain
) {
}
