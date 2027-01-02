package com.steadtrack.integration.core.credential;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.integration.core.config.IntegrationCryptoProperties;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * 基于环境变量/配置属性的 AES-256 主密钥提供器。
 *
 * <p>优先加载 {@code masterKeys} 多版本映射；若存在单版本 {@code masterKey} 且
 * {@code activeKeyVersion} 尚未在映射中声明，则回退挂载到 {@code activeKeyVersion}。</p>
 */
public class EnvMasterKeyProvider implements MasterKeyProvider {

    private static final int AES_256_KEY_BYTES = 32;
    private static final String MISSING_MESSAGE = "集成凭据主密钥未配置或版本缺失";
    private static final String INVALID_MESSAGE = "集成凭据主密钥格式非法（需为 Base64 编码的 32 字节密钥）";

    private final Map<Integer, SecretKey> keysByVersion;
    private final int activeKeyVersion;

    /**
     * 根据加密配置构建主密钥提供器并预校验所有已配置的密钥格式与长度。
     *
     * @param properties 加密配置属性
     */
    public EnvMasterKeyProvider(IntegrationCryptoProperties properties) {
        if (properties == null) {
            this.keysByVersion = Map.of();
            this.activeKeyVersion = 1;
            return;
        }
        this.activeKeyVersion = properties.getActiveKeyVersion();
        Map<Integer, SecretKey> loaded = new LinkedHashMap<>();
        Map<Integer, String> configuredMap = properties.getMasterKeys();
        if (configuredMap != null) {
            for (Map.Entry<Integer, String> entry : configuredMap.entrySet()) {
                Integer version = entry.getKey();
                String encoded = entry.getValue();
                if (version != null && encoded != null && !encoded.isBlank()) {
                    loaded.put(version, decodeAes256Key(encoded));
                }
            }
        }
        String fallbackKey = properties.getMasterKey();
        if (fallbackKey != null && !fallbackKey.isBlank() && !loaded.containsKey(activeKeyVersion)) {
            loaded.put(activeKeyVersion, decodeAes256Key(fallbackKey));
        }
        this.keysByVersion = Map.copyOf(loaded);
    }

    @Override
    public SecretKey getActiveKey() {
        return getKey(activeKeyVersion);
    }

    @Override
    public int activeKeyVersion() {
        return activeKeyVersion;
    }

    @Override
    public SecretKey getKey(int version) {
        SecretKey key = keysByVersion.get(version);
        if (key == null) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, MISSING_MESSAGE);
        }
        return key;
    }

    @Override
    public boolean isConfigured() {
        return keysByVersion.containsKey(activeKeyVersion);
    }

    private static SecretKey decodeAes256Key(String base64Key) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, INVALID_MESSAGE);
        }
        try {
            if (decoded.length != AES_256_KEY_BYTES) {
                throw new BusinessException(ErrorCode.CREDENTIAL_DECRYPT_FAILED, INVALID_MESSAGE);
            }
            return new SecretKeySpec(decoded, "AES");
        } finally {
            Arrays.fill(decoded, (byte) 0);
        }
    }
}
