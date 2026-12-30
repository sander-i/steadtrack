package com.steadtrack.integration.core.credential;

import com.steadtrack.integration.spi.model.IntegrationCallContext;
import java.util.Optional;

/**
 * 宿主凭据解析端口。
 *
 * <p>解耦核心治理内核与底层持久化实现，使 Phase 1 保持零 DB 依赖。</p>
 */
public interface CredentialResolutionPort {

    /**
     * 解析当前集成调用上下文对应的托管凭据与连接元数据。
     *
     * @param context 集成调用上下文
     * @return 解析后的凭据载荷（仅限宿主边界内使用）
     */
    ResolvedCredential resolve(IntegrationCallContext context);

    /**
     * 解析指定连接的入站 Webhook 签名校验密钥。
     *
     * @param connectionId 连接主键 ID
     * @return Webhook 签名密钥，未配置时返回 {@link Optional#empty()}
     */
    Optional<String> resolveWebhookSecret(long connectionId);

    /**
     * 解析指定连接的 JWT RS256 签名私钥（PKCS#8 PEM）。
     *
     * @param connectionId 连接主键 ID
     * @return PKCS#8 PEM 私钥文本，未配置时返回 {@link Optional#empty()}
     */
    default Optional<String> resolveSigningPrivateKey(long connectionId) {
        return Optional.empty();
    }
}
