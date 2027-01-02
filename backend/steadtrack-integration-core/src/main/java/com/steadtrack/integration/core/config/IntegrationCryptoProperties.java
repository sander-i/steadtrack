package com.steadtrack.integration.core.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 集成托管凭据主密钥与版本轮换配置。
 */
@ConfigurationProperties(prefix = "steadtrack.integrations.crypto")
public class IntegrationCryptoProperties {

    /** 单版本 Base64 编码的 32 字节（AES-256）主密钥，映射到 {@link #activeKeyVersion}。 */
    private String masterKey;

    /** 多版本主密钥映射（keyVersion -> Base64 编码的 32 字节 AES-256 密钥），用于零停机轮换。 */
    private Map<Integer, String> masterKeys = new LinkedHashMap<>();

    /** 当前加密使用的激活主密钥版本号。 */
    private int activeKeyVersion = 1;

    public String getMasterKey() {
        return masterKey;
    }

    public void setMasterKey(String masterKey) {
        this.masterKey = masterKey;
    }

    public Map<Integer, String> getMasterKeys() {
        return masterKeys;
    }

    public void setMasterKeys(Map<Integer, String> masterKeys) {
        this.masterKeys = masterKeys == null ? new LinkedHashMap<>() : new LinkedHashMap<>(masterKeys);
    }

    public int getActiveKeyVersion() {
        return activeKeyVersion;
    }

    public void setActiveKeyVersion(int activeKeyVersion) {
        this.activeKeyVersion = activeKeyVersion;
    }
}
