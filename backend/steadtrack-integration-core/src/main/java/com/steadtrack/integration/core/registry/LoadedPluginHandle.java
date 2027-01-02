package com.steadtrack.integration.core.registry;

import com.steadtrack.integration.spi.plugin.IntegrationProvider;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 运行期已加载 Provider 句柄，支持引用计数租约与热切换优雅排空（Graceful Drain）。
 */
public final class LoadedPluginHandle {

    private final String pluginId;
    private final String pluginVersion;
    private final String sha256;
    private final ProviderKey key;
    private final IntegrationProvider provider;
    private final Instant loadedAt;
    private final AtomicInteger inFlightCalls = new AtomicInteger(0);
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final Object drainMonitor = new Object();

    public LoadedPluginHandle(
            String pluginId,
            String pluginVersion,
            String sha256,
            ProviderKey key,
            IntegrationProvider provider,
            Instant loadedAt) {
        this.pluginId = Objects.requireNonNull(pluginId, "pluginId must not be null");
        this.pluginVersion = Objects.requireNonNull(pluginVersion, "pluginVersion must not be null");
        this.sha256 = sha256 == null ? "" : sha256;
        this.key = Objects.requireNonNull(key, "key must not be null");
        this.provider = Objects.requireNonNull(provider, "provider must not be null");
        this.loadedAt = loadedAt == null ? Instant.now() : loadedAt;
    }

    /**
     * 尝试获取一次在途调用租约；若句柄已进入排空状态则返回 {@code false}。
     *
     * @return 是否成功取得租约
     */
    public boolean tryAcquire() {
        while (true) {
            if (draining.get()) {
                return false;
            }
            int current = inFlightCalls.get();
            if (inFlightCalls.compareAndSet(current, current + 1)) {
                if (draining.get()) {
                    release();
                    return false;
                }
                return true;
            }
        }
    }

    /**
     * 释放一次在途调用租约；归零且处于排空状态时唤醒等待线程。
     */
    public void release() {
        int remaining = inFlightCalls.decrementAndGet();
        if (remaining <= 0 && draining.get()) {
            synchronized (drainMonitor) {
                drainMonitor.notifyAll();
            }
        }
    }

    /**
     * 标记句柄进入排空状态，不再接受新调用。
     */
    public void beginDrain() {
        draining.set(true);
        if (inFlightCalls.get() <= 0) {
            synchronized (drainMonitor) {
                drainMonitor.notifyAll();
            }
        }
    }

    /**
     * 等待在途调用归零。
     *
     * @param timeout 最大等待时长
     * @return {@code true} 表示已完全排空；{@code false} 表示超时或线程被中断
     */
    public boolean awaitDrain(Duration timeout) {
        beginDrain();
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        synchronized (drainMonitor) {
            while (inFlightCalls.get() > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                long waitMillis = remainingNanos / 1_000_000L;
                int waitNanos = (int) (remainingNanos % 1_000_000L);
                try {
                    drainMonitor.wait(waitMillis, waitNanos);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    public String getPluginId() {
        return pluginId;
    }

    public String getPluginVersion() {
        return pluginVersion;
    }

    public String getSha256() {
        return sha256;
    }

    public ProviderKey getKey() {
        return key;
    }

    public IntegrationProvider getProvider() {
        return provider;
    }

    public Instant getLoadedAt() {
        return loadedAt;
    }

    public int getInFlightCalls() {
        return Math.max(0, inFlightCalls.get());
    }

    public boolean isDraining() {
        return draining.get();
    }
}
