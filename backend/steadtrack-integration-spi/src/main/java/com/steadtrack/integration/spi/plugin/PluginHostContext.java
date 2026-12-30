package com.steadtrack.integration.spi.plugin;

import com.steadtrack.integration.spi.http.HttpExecutorPort;

import java.time.Clock;

/**
 * 宿主在插件初始化阶段注入的运行上下文。
 */
public interface PluginHostContext {

    /**
     * 获取受治理的 HTTP 执行端口。
     *
     * @return HTTP 执行端口
     */
    HttpExecutorPort httpExecutor();

    /**
     * 获取凭据签名与验签端口。
     *
     * @return 凭据签名端口
     */
    CredentialSignerPort credentialSigner();

    /**
     * 获取敏感信息脱敏端口。
     *
     * @return 脱敏端口
     */
    SecretRedactorPort secretRedactor();

    /**
     * 获取 JSON 编解码端口。
     *
     * @return JSON 编解码端口
     */
    JsonCodecPort jsonCodec();

    /**
     * 获取宿主统一时钟。
     *
     * @return 时钟实例
     */
    Clock clock();

    /**
     * 获取指定名称的插件日志器。
     *
     * @param name 日志器名称
     * @return 日志器实例
     */
    PluginLogger logger(String name);
}
