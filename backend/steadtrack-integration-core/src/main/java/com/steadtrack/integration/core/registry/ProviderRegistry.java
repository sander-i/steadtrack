package com.steadtrack.integration.core.registry;

import com.steadtrack.integration.spi.capability.ProviderDomain;
import com.steadtrack.integration.spi.exception.ProviderErrorKind;
import com.steadtrack.integration.spi.exception.ProviderException;
import java.util.HashMap;
import java.util.Map;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 线程安全的 Provider 动态注册中心。
 *
 * <p>支持按 {@code (domain, vendor, apiVersion)} 原子热替换、优雅排空租约调用与按插件 ID 批量摘除。</p>
 */
public class ProviderRegistry {

    private static final int MAX_LEASE_RETRIES = 3;

    private volatile Map<ProviderKey, LoadedPluginHandle> registry = Map.of();

    /**
     * 原子注册或热替换一个 Provider 句柄；若存在旧句柄则标记其进入排空并返回供调用方等待回收。
     *
     * @param newHandle 新句柄
     * @return 被替换的旧句柄（若无则为空）
     */
    public synchronized Optional<LoadedPluginHandle> registerOrSwap(LoadedPluginHandle newHandle) {
        var next = new HashMap<>(registry);
        LoadedPluginHandle previous = next.put(newHandle.getKey(), newHandle);
        if (previous == newHandle) {
            return Optional.empty();
        }
        if (previous != null && !previous.getPluginId().equals(newHandle.getPluginId())) {
            throw new IllegalArgumentException("Provider 已被其他插件注册：" + newHandle.getKey());
        }
        registry = Map.copyOf(next);
        if (previous != null) {
            previous.beginDrain();
        }
        return Optional.ofNullable(previous);
    }

    /**
     * 摘除指定插件 ID 注册的全部 Provider 句柄并标记排空。
     *
     * @param pluginId 插件 ID
     * @return 被摘除的句柄列表
     */
    public List<LoadedPluginHandle> removeByPluginId(String pluginId) {
        return replacePlugin(pluginId, List.of());
    }

    /** 在私有副本上完成校验和增删，一次发布整代路由，读者不会见到半更新状态。 */
    public synchronized List<LoadedPluginHandle> replacePlugin(String pluginId, List<LoadedPluginHandle> handles) {
        var next = new HashMap<>(registry);
        var previous = registry.values().stream().filter(h -> h.getPluginId().equals(pluginId)).toList();
        previous.forEach(h -> next.remove(h.getKey()));
        for (LoadedPluginHandle handle : handles) {
            if (!pluginId.equals(handle.getPluginId()) || handle.isDraining()
                    || next.putIfAbsent(handle.getKey(), handle) != null) {
                throw new IllegalArgumentException("Provider 插件标识不符或注册键冲突：" + handle.getKey());
            }
        }
        registry = Map.copyOf(next);
        previous.forEach(LoadedPluginHandle::beginDrain);
        return previous;
    }

    /**
     * 按 {@code (domain, vendor, apiVersion)} 查找当前生效的句柄。
     *
     * @param domain 领域
     * @param vendor 厂商
     * @param apiVersion API 版本
     * @return 句柄（若未注册则为空）
     */
    public Optional<LoadedPluginHandle> resolve(ProviderDomain domain, String vendor, String apiVersion) {
        return Optional.ofNullable(registry.get(new ProviderKey(domain, vendor, apiVersion)));
    }

    /** 可选能力也必须在租约内调用，避免验签和归一化过程中卸载插件。 */
    public <T, R> Optional<R> executeIfSupported(
            ProviderDomain domain, String vendor, String apiVersion, Class<T> type, Function<T, R> action) {
        if (resolve(domain, vendor, apiVersion).filter(h -> type.isInstance(h.getProvider())).isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(executeWithLease(domain, vendor, apiVersion, type, action));
    }

    /**
     * 在在途调用租约保护下执行 Provider 操作，确保热切换期间正在执行的调用不被中断或提前卸载。
     *
     * @param domain 领域
     * @param vendor 厂商
     * @param apiVersion API 版本
     * @param requiredType 期望的端口类型
     * @param action 调用函数
     * @param <T> Provider 类型
     * @param <R> 返回类型
     * @return 调用结果
     */
    public <T, R> R executeWithLease(
            ProviderDomain domain,
            String vendor,
            String apiVersion,
            Class<T> requiredType,
            Function<T, R> action) {
        ProviderKey key = new ProviderKey(domain, vendor, apiVersion);
        for (int attempt = 0; attempt < MAX_LEASE_RETRIES; attempt++) {
            LoadedPluginHandle handle = registry.get(key);
            if (handle == null) {
                throw new ProviderException(
                        ProviderErrorKind.NOT_FOUND,
                        "未找到匹配的集成插件：" + key,
                        ProviderException.NO_HTTP_STATUS,
                        false,
                        vendor,
                        "PROVIDER_NOT_FOUND");
            }
            if (!handle.tryAcquire()) {
                continue;
            }
            try {
                var provider = handle.getProvider();
                if (!requiredType.isInstance(provider)) {
                    throw new ProviderException(
                            ProviderErrorKind.CAPABILITY_MISSING,
                            "插件 " + key + " 未实现端口：" + requiredType.getSimpleName(),
                            ProviderException.NO_HTTP_STATUS,
                            false,
                            vendor,
                            "PROVIDER_TYPE_MISMATCH");
                }
                return action.apply(requiredType.cast(provider));
            } finally {
                handle.release();
            }
        }
        throw new ProviderException(
                ProviderErrorKind.TRANSIENT,
                "插件正在热切换，未能获取执行租约：" + key,
                ProviderException.NO_HTTP_STATUS,
                true,
                vendor,
                "PROVIDER_RELOADING");
    }

    /**
     * 返回当前全部已注册句柄的不可变快照列表（按键排序）。
     *
     * @return 句柄快照列表
     */
    public List<LoadedPluginHandle> listLoaded() {
        return registry.values().stream()
                .sorted(Comparator.comparing(h -> h.getKey().toString()))
                .toList();
    }
}
