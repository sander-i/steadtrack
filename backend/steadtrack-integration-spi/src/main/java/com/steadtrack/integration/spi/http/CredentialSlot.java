package com.steadtrack.integration.spi.http;

/**
 * 逻辑凭据槽位描述符。
 *
 * <p>仅用于声明宿主需要注入的认证槽位名称与认证方案，严禁承载任何明文密钥或令牌。
 *
 * @param slotName 逻辑槽位名称，不可为空白
 * @param scheme 认证方案（例如 {@code "bearer"}、{@code "basic"}），可为 {@code null}
 */
public record CredentialSlot(String slotName, String scheme) {

    /**
     * 默认凭据槽位常量。
     */
    public static final CredentialSlot DEFAULT = new CredentialSlot("default", null);

    /**
     * 紧凑构造器：校验槽位名称非空白。
     */
    public CredentialSlot {
        if (slotName == null || slotName.isBlank()) {
            throw new IllegalArgumentException("slotName must not be blank");
        }
        slotName = slotName.trim();
        scheme = scheme == null || scheme.isBlank() ? null : scheme.trim();
    }
}
