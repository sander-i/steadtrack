package com.steadtrack.integration.core.credential;

import javax.crypto.SecretKey;

/**
 * 集成凭据信封加密主密钥提供器接口。
 *
 * <p>支持多版本密钥并存与零停机轮换。</p>
 */
public interface MasterKeyProvider {

    /**
     * 获取当前激活版本的主密钥（用于新凭据加密）。
     *
     * @return AES-256 主密钥
     */
    SecretKey getActiveKey();

    /**
     * 获取当前激活的主密钥版本号。
     *
     * @return 激活版本号
     */
    int activeKeyVersion();

    /**
     * 按版本号获取对应的历史或当前主密钥（用于解密已有密文）。
     *
     * @param version 主密钥版本号
     * @return 对应版本的 AES-256 主密钥
     */
    SecretKey getKey(int version);

    /**
     * 判断当前是否已正确配置激活版本主密钥。
     *
     * @return 若可用则返回 {@code true}
     */
    boolean isConfigured();
}
