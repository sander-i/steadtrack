package com.steadtrack.integration.spi.plugin;

/**
 * 宿主提供的敏感信息脱敏端口。
 */
public interface SecretRedactorPort {

    /**
     * 对输入文本中的潜在密钥、令牌等敏感内容进行脱敏处理。
     *
     * @param text 原始文本
     * @return 脱敏后的安全文本
     */
    String redact(String text);
}
