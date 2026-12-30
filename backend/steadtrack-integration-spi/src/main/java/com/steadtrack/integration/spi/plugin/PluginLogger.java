package com.steadtrack.integration.spi.plugin;

/**
 * 宿主向插件暴露的日志门面接口。
 */
public interface PluginLogger {

    /**
     * 记录 DEBUG 级别日志。
     *
     * @param message 日志消息
     */
    void debug(String message);

    /**
     * 记录带参数的 DEBUG 级别日志。
     *
     * @param format 消息模板
     * @param args 模板参数
     */
    void debug(String format, Object... args);

    /**
     * 记录 INFO 级别日志。
     *
     * @param message 日志消息
     */
    void info(String message);

    /**
     * 记录带参数的 INFO 级别日志。
     *
     * @param format 消息模板
     * @param args 模板参数
     */
    void info(String format, Object... args);

    /**
     * 记录 WARN 级别日志。
     *
     * @param message 日志消息
     */
    void warn(String message);

    /**
     * 记录带参数的 WARN 级别日志。
     *
     * @param format 消息模板
     * @param args 模板参数
     */
    void warn(String format, Object... args);

    /**
     * 记录 ERROR 级别日志。
     *
     * @param message 日志消息
     */
    void error(String message);

    /**
     * 记录带异常堆栈的 ERROR 级别日志。
     *
     * @param message 日志消息
     * @param cause 异常对象
     */
    void error(String message, Throwable cause);
}
