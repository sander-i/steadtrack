package com.steadtrack.integration.spi.plugin;

import java.util.Map;

/**
 * 宿主提供的 JSON 编解码端口，避免插件绑定特定 JSON 库。
 */
public interface JsonCodecPort {

    /**
     * 将对象序列化为 JSON 字符串。
     *
     * @param value 待序列化对象
     * @return JSON 字符串
     */
    String toJson(Object value);

    /**
     * 将 JSON 字符串反序列化为指定类型对象。
     *
     * @param json JSON 字符串
     * @param type 目标类型
     * @param <T> 目标类型参数
     * @return 反序列化后的对象实例
     */
    <T> T fromJson(String json, Class<T> type);

    /**
     * 将 JSON 对象文本解析为键值映射。
     *
     * @param json JSON 对象字符串
     * @return 解析后的键值映射
     */
    Map<String, Object> parseObject(String json);
}
