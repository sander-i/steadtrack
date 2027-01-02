package com.steadtrack.integration.spi.plugin;

import com.steadtrack.integration.spi.model.IntegrationCallContext;

import java.util.Map;

/**
 * 宿主提供的凭据签名与验签端口，确保私钥与签名密钥始终不离开宿主边界。
 */
public interface CredentialSignerPort {

    /**
     * 使用宿主托管的私钥对 JWT 执行 RS256 签名。
     *
     * @param context 集成调用上下文
     * @param headers JWT 头部字段
     * @param claims JWT 载荷声明
     * @return 签名后的紧凑 JWT 字符串
     */
    String signJwtRs256(IntegrationCallContext context, Map<String, Object> headers, Map<String, Object> claims);

    /**
     * 使用宿主托管的密钥校验载荷的 HMAC-SHA256 十六进制签名。
     *
     * @param context 集成调用上下文
     * @param payload 原始字节载荷
     * @param expectedHexSignature 预期的十六进制签名摘要
     * @return 验签通过返回 {@code true}，否则返回 {@code false}
     */
    boolean verifyHmacSha256(IntegrationCallContext context, byte[] payload, String expectedHexSignature);
}
