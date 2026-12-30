package com.steadtrack.integration.core.registry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.integration.core.config.IntegrationPluginProperties;
import com.steadtrack.integration.core.registry.PluginIntegrityVerifier.VerifiedPluginPackage;
import com.steadtrack.integration.core.registry.PluginRuntimeStatus.ProviderStatus;
import com.steadtrack.integration.core.registry.PluginRuntimeStatus.ReloadReport;
import com.steadtrack.integration.spi.SpiVersion;
import com.steadtrack.integration.spi.exception.ProviderErrorKind;
import com.steadtrack.integration.spi.exception.ProviderException;
import com.steadtrack.integration.spi.http.HttpExecutorPort;
import com.steadtrack.integration.spi.plugin.CredentialSignerPort;
import com.steadtrack.integration.spi.plugin.IntegrationProvider;
import com.steadtrack.integration.spi.plugin.JsonCodecPort;
import com.steadtrack.integration.spi.plugin.PluginHostContext;
import com.steadtrack.integration.spi.plugin.PluginLogger;
import com.steadtrack.integration.spi.plugin.SecretRedactorPort;
import com.steadtrack.integration.spi.plugin.SteadTrackProviderPlugin;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.pf4j.ClassLoadingStrategy;
import org.pf4j.DefaultPluginManager;
import org.pf4j.PluginClassLoader;
import org.pf4j.PluginDescriptor;
import org.pf4j.PluginWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/**
 * 基于 PF4J 的外部目录插件运行期动态热加载运行时（Phase 0 核心骨架）。
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>每次热加载将外部 JAR 复制到独立的暂存代数目录，避免 Windows 文件锁阻碍外部原地替换；</li>
 *   <li>预检阶段校验路径越界、{@code MANIFEST.MF} 完整性、入口类存在与 {@link SpiVersion} ABI 兼容性，
 *       任何失败均不影响既有在线插件；</li>
 *   <li>使用 PF4J {@link PluginClassLoader}（Plugin-First 策略）隔离厂商依赖；</li>
 *   <li>通过 {@link ProviderRegistry#replacePlugin} 原子热切换后，对旧句柄执行有界优雅排空再调用
 *       {@link SteadTrackProviderPlugin#shutdown()} 并卸载旧 ClassLoader。</li>
 * </ul>
 */
public class Pf4jPluginRuntimeService {

    private static final Logger log = LoggerFactory.getLogger(Pf4jPluginRuntimeService.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final IntegrationPluginProperties properties;
    private final ProviderRegistry providerRegistry;
    private final PluginIntegrityVerifier verifier;
    private final PluginHostContext hostContext;
    private final Clock clock;
    private final AtomicLong generationSeq = new AtomicLong(0L);
    private final ConcurrentHashMap<String, ActivePluginGeneration> activePlugins = new ConcurrentHashMap<>();
    private final Object reloadLock = new Object();
    private final Path stagingBaseDir;
    private volatile boolean closed;

    /**
     * 构造 PF4J 动态插件运行时（兼容测试环境最小 {@link PluginHostContext}）。
     */
    public Pf4jPluginRuntimeService(
            IntegrationPluginProperties properties,
            ProviderRegistry providerRegistry,
            PluginIntegrityVerifier verifier,
            ObjectMapper objectMapper,
            Clock clock) {
        this(properties, providerRegistry, verifier, objectMapper, clock, null, null, null);
    }

    /**
     * 构造 PF4J 动态插件运行时并注入真实的宿主治理能力端口。
     *
     * @param properties 插件配置属性
     * @param providerRegistry 动态注册中心
     * @param verifier 插件完整性与 ABI 校验器
     * @param objectMapper JSON 序列化器
     * @param clock 宿主机统一时钟
     * @param governedHttpExecutor 受治理 HTTP 执行器（可空则回退最小占位）
     * @param credentialSigner 宿主凭据签名器（可空则回退最小占位）
     * @param secretRedactor 统一脱敏器（可空则回退直通）
     */
    public Pf4jPluginRuntimeService(
            IntegrationPluginProperties properties,
            ProviderRegistry providerRegistry,
            PluginIntegrityVerifier verifier,
            ObjectMapper objectMapper,
            Clock clock,
            HttpExecutorPort governedHttpExecutor,
            CredentialSignerPort credentialSigner,
            SecretRedactorPort secretRedactor) {
        this.properties = properties;
        this.providerRegistry = providerRegistry;
        this.verifier = verifier;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.hostContext = createHostContext(
                objectMapper, this.clock, governedHttpExecutor, credentialSigner, secretRedactor);
        try {
            this.stagingBaseDir = Files.createTempDirectory("steadtrack-plugins-staging-");
        } catch (IOException ex) {
            throw new IllegalStateException("无法创建插件热加载暂存目录", ex);
        }
    }

    /**
     * 应用启动完成后按配置自动扫描并加载外部插件目录（目录不存在或为空时安全跳过）。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!properties.isEnabled() || !properties.isAutoLoadOnStartup()) {
            return;
        }
        try {
            ReloadReport report = reloadFromDirectory();
            log.info("插件目录初始加载完成 loaded={} rejected={}",
                    report.loadedPlugins().size(), report.rejectedFiles().size());
        } catch (Exception ex) {
            log.warn("插件目录初始加载失败（不阻塞主服务启动）err={} msg={}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /**
     * 扫描外部插件目录并执行校验、预加载、原子热切换与旧版本优雅排空。
     *
     * @return 本次热加载报告
     */
    public ReloadReport reloadFromDirectory() {
        synchronized (reloadLock) {
            if (closed || !properties.isEnabled()) {
                return new ReloadReport(List.of(), List.of(), List.of(), true);
            }
            Path pluginsDir = Path.of(properties.getDir()).toAbsolutePath().normalize();
            if (!Files.isDirectory(pluginsDir)) {
                log.debug("外部插件目录不存在，跳过加载 dir={}", pluginsDir);
                return new ReloadReport(List.of(), List.of(), List.of(), true);
            }

            List<Path> jarFiles;
            try (Stream<Path> stream = Files.list(pluginsDir)) {
                jarFiles = stream
                        .filter(p -> Files.isRegularFile(p)
                                && p.getFileName().toString().toLowerCase().endsWith(".jar"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
            } catch (IOException ex) {
                throw new IllegalStateException("扫描外部插件目录失败：" + pluginsDir, ex);
            }

            List<String> loaded = new ArrayList<>();
            List<String> reloaded = new ArrayList<>();
            List<String> rejected = new ArrayList<>();
            boolean allDrainedCleanly = true;

            for (Path jarPath : jarFiles) {
                VerifiedPluginPackage pkg;
                try {
                    pkg = verifier.verify(pluginsDir, jarPath, SpiVersion.CURRENT);
                    if (properties.isVerifyChecksum()) {
                        verifier.verifyChecksum(pkg);
                    }
                } catch (RuntimeException ex) {
                    String reason = jarPath.getFileName() + ": " + ex.getMessage();
                    rejected.add(reason);
                    log.warn("拒绝加载外部插件 {}", reason);
                    continue;
                }

                ActivePluginGeneration existing = activePlugins.get(pkg.pluginId());
                if (existing != null
                        && existing.version().equals(pkg.pluginVersion())
                        && existing.sha256().equals(pkg.sha256())) {
                    loaded.add(pkg.pluginId());
                    continue;
                }

                ActivePluginGeneration nextGen;
                try {
                    nextGen = loadSingleGeneration(pkg);
                } catch (RuntimeException ex) {
                    String reason = jarPath.getFileName() + ": " + ex.getMessage();
                    rejected.add(reason);
                    log.warn("预加载插件失败（旧版本保持在线）{}", reason);
                    continue;
                }

                List<LoadedPluginHandle> oldHandlesToDrain;
                try {
                    oldHandlesToDrain = providerRegistry.replacePlugin(pkg.pluginId(), nextGen.handles());
                } catch (IllegalArgumentException ex) {
                    shutdownGeneration(nextGen);
                    rejected.add(jarPath.getFileName() + ": " + ex.getMessage());
                    continue;
                }
                if (existing != null) {
                    reloaded.add(pkg.pluginId());
                }
                activePlugins.put(pkg.pluginId(), nextGen);
                loaded.add(pkg.pluginId());

                if (existing != null) {
                    boolean drained = drainAndShutdown(existing, oldHandlesToDrain);
                    if (!drained) {
                        allDrainedCleanly = false;
                    }
                }
            }

            return new ReloadReport(
                    List.copyOf(loaded),
                    List.copyOf(reloaded),
                    List.copyOf(rejected),
                    allDrainedCleanly);
        }
    }

    /**
     * 优雅排空并卸载指定插件。
     *
     * @param pluginId 插件 ID
     * @return 是否在超时窗口内完全排空
     */
    public boolean unloadPlugin(String pluginId) {
        synchronized (reloadLock) {
            ActivePluginGeneration existing = activePlugins.remove(pluginId);
            if (existing == null) {
                return true;
            }
            List<LoadedPluginHandle> removed = providerRegistry.removeByPluginId(pluginId);
            return drainAndShutdown(existing, removed);
        }
    }

    /**
     * 返回当前已加载插件与 Provider 的只读运行状态快照。
     *
     * @return 插件状态列表
     */
    public List<PluginRuntimeStatus> listPluginStatuses() {
        return activePlugins.values().stream()
                .sorted(Comparator.comparing(ActivePluginGeneration::pluginId))
                .map(gen -> new PluginRuntimeStatus(
                        gen.pluginId(),
                        gen.version(),
                        gen.sha256(),
                        gen.loadedAt(),
                        gen.handles().stream()
                                .map(h -> new ProviderStatus(
                                        h.getKey().domain(),
                                        h.getKey().vendor(),
                                        h.getKey().apiVersion(),
                                        h.getProvider().descriptor().displayName(),
                                        h.getProvider().descriptor().capabilities(),
                                        h.getInFlightCalls(),
                                        h.isDraining()))
                                .toList()))
                .toList();
    }

    /**
     * 应用关闭时优雅排空并卸载全部外部插件。
     */
    @PreDestroy
    public void shutdownAll() {
        synchronized (reloadLock) {
            List<String> ids = List.copyOf(activePlugins.keySet());
            for (String id : ids) {
                unloadPlugin(id);
            }
            closed = true;
            deleteEmptyStagingRoot();
        }
    }

    private ActivePluginGeneration loadSingleGeneration(VerifiedPluginPackage pkg) {
        long genId = generationSeq.incrementAndGet();
        Path genDir = stagingBaseDir.resolve(pkg.pluginId() + "-gen-" + genId);
        IsolatedPf4jManager manager = null;
        SteadTrackProviderPlugin pluginInstance = null;
        try {
            Files.createDirectories(genDir);
            Path stagedJar = genDir.resolve(pkg.jarPath().getFileName());
            Files.copy(pkg.jarPath(), stagedJar, StandardCopyOption.REPLACE_EXISTING);

            if (!verifier.computeSha256(stagedJar).equals(pkg.sha256())) {
                throw new IllegalArgumentException("插件暂存副本与预检摘要不符");
            }
            manager = new IsolatedPf4jManager(genDir);
            String loadedId = manager.loadPlugin(stagedJar);
            if (loadedId == null) {
                throw new IllegalStateException("PF4J 未能识别或加载插件包：" + pkg.jarPath().getFileName());
            }
            manager.startPlugin(loadedId);

            PluginWrapper wrapper = manager.getPlugin(loadedId);
            if (wrapper == null) {
                throw new IllegalStateException("PF4J 启动后未找到插件包装器：" + loadedId);
            }
            ClassLoader pluginClassLoader = wrapper.getPluginClassLoader();
            Class<?> entryClass = pluginClassLoader.loadClass(pkg.pluginClass());
            if (!SteadTrackProviderPlugin.class.isAssignableFrom(entryClass)) {
                throw new IllegalArgumentException(
                        "入口类未实现 SteadTrackProviderPlugin：" + pkg.pluginClass());
            }
            pluginInstance = (SteadTrackProviderPlugin) entryClass.getDeclaredConstructor().newInstance();
            pluginInstance.initialize(hostContext);

            List<IntegrationProvider> providers = Optional.ofNullable(pluginInstance.getProviders())
                    .orElse(List.of());
            if (providers.isEmpty()) {
                throw new IllegalArgumentException("插件未注册任何 IntegrationProvider：" + pkg.pluginId());
            }
            Instant now = clock.instant();
            List<LoadedPluginHandle> handles = new ArrayList<>();
            for (IntegrationProvider provider : providers) {
                ProviderKey key = ProviderKey.of(provider.descriptor());
                handles.add(new LoadedPluginHandle(
                        pkg.pluginId(), pkg.pluginVersion(), pkg.sha256(), key, provider, now));
            }
            return new ActivePluginGeneration(
                    pkg.pluginId(), pkg.pluginVersion(), pkg.sha256(), now,
                    genDir, manager, loadedId, pluginInstance, List.copyOf(handles));
        } catch (Exception | LinkageError ex) {
            if (pluginInstance != null) {
                try {
                    pluginInstance.shutdown();
                } catch (Exception shutdownEx) {
                    log.debug("回滚失败插件 shutdown 异常 pluginId={} err={}",
                            pkg.pluginId(), shutdownEx.getMessage());
                }
            }
            if (manager != null) {
                try {
                    manager.stopPlugins();
                    manager.unloadPlugins();
                } catch (Exception stopEx) {
                    log.debug("回滚失败插件 PF4J 卸载异常 pluginId={} err={}",
                            pkg.pluginId(), stopEx.getMessage());
                }
            }
            deleteRecursivelyQuietly(genDir);
            if (ex instanceof RuntimeException rte) {
                throw rte;
            }
            throw new IllegalStateException("加载插件失败：" + ex.getMessage(), ex);
        }
    }

    private boolean drainAndShutdown(
            ActivePluginGeneration gen, List<LoadedPluginHandle> handlesToDrain) {
        long deadline = System.nanoTime() + Duration.ofSeconds(Math.max(0, properties.getDrainTimeoutSeconds())).toNanos();
        for (LoadedPluginHandle handle : handlesToDrain) {
            if (!handle.awaitDrain(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
                log.warn("旧插件仍有在途调用，延后卸载 pluginId={} version={}", gen.pluginId(), gen.version());
                Thread.startVirtualThread(() -> {
                    for (LoadedPluginHandle pending : handlesToDrain) {
                        while (!pending.awaitDrain(Duration.ofHours(1))) {
                            if (Thread.currentThread().isInterrupted()) {
                                return;
                            }
                        }
                    }
                    shutdownGeneration(gen);
                });
                return false;
            }
        }
        shutdownGeneration(gen);
        return true;
    }

    private void shutdownGeneration(ActivePluginGeneration gen) {
        try {
            gen.plugin().shutdown();
        } catch (Exception ex) {
            log.warn("旧插件 shutdown 异常 pluginId={} version={} err={}",
                    gen.pluginId(), gen.version(), ex.getMessage());
        }
        try {
            gen.manager().stopPlugin(gen.pf4jPluginId());
            gen.manager().unloadPlugin(gen.pf4jPluginId());
        } catch (Exception ex) {
            log.warn("旧插件 PF4J 卸载异常 pluginId={} version={} err={}",
                    gen.pluginId(), gen.version(), ex.getMessage());
        }
        deleteRecursivelyQuietly(gen.stagingDir());
        if (closed) {
            deleteEmptyStagingRoot();
        }
    }

    private void deleteEmptyStagingRoot() {
        try {
            Files.deleteIfExists(stagingBaseDir);
        } catch (IOException ignored) {
            // 排空中的插件仍持有子目录，最后一个卸载者负责清理。
        }
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Windows 下句柄释放可能略有延迟，尽力清理暂存副本
                }
            });
        } catch (IOException ignored) {
            // 忽略暂存目录清理异常
        }
    }

    /**
     * 专用的隔离 PF4J 管理器：每个插件代拥有独立 ClassLoader，
     * 并禁用 PF4J 默认系统版本拦截（由 {@link PluginIntegrityVerifier} 统一校验 {@link SpiVersion}）。
     */
    private static final class IsolatedPf4jManager extends DefaultPluginManager {

        private IsolatedPf4jManager(Path pluginsRoot) {
            super(pluginsRoot);
            setSystemVersion(SpiVersion.CURRENT);
        }

        @Override
        protected boolean isPluginValid(PluginWrapper pluginWrapper) {
            PluginDescriptor descriptor = pluginWrapper.getDescriptor();
            return descriptor != null
                    && descriptor.getPluginId() != null
                    && !descriptor.getPluginId().isBlank();
        }

        @Override
        protected org.pf4j.PluginLoader createPluginLoader() {
            return new org.pf4j.JarPluginLoader(this) {
                @Override
                public ClassLoader loadPlugin(Path pluginPath, PluginDescriptor pluginDescriptor) {
                    PluginClassLoader classLoader = new PluginClassLoader(
                            pluginManager,
                            pluginDescriptor,
                            getClass().getClassLoader(),
                            ClassLoadingStrategy.PDA);
                    classLoader.addFile(pluginPath.toFile());
                    return classLoader;
                }
            };
        }
    }

    private static PluginHostContext createHostContext(
            ObjectMapper objectMapper,
            Clock clock,
            HttpExecutorPort injectedHttpExecutor,
            CredentialSignerPort injectedSigner,
            SecretRedactorPort injectedRedactor) {
        ObjectMapper safeMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        HttpExecutorPort httpExecutor = injectedHttpExecutor != null ? injectedHttpExecutor : (ctx, req) -> {
            throw new ProviderException(
                    ProviderErrorKind.CAPABILITY_MISSING,
                    "受治理 HTTP 执行管线未注入",
                    ProviderException.NO_HTTP_STATUS,
                    false,
                    null,
                    "HTTP_EXECUTOR_NOT_READY");
        };
        CredentialSignerPort signer = injectedSigner != null ? injectedSigner : new CredentialSignerPort() {
            @Override
            public String signJwtRs256(
                    com.steadtrack.integration.spi.model.IntegrationCallContext context,
                    Map<String, Object> headers,
                    Map<String, Object> claims) {
                throw new ProviderException(
                        ProviderErrorKind.CAPABILITY_MISSING,
                        "受控凭据签名器未注入",
                        ProviderException.NO_HTTP_STATUS,
                        false,
                        null,
                        "SIGNER_NOT_READY");
            }

            @Override
            public boolean verifyHmacSha256(
                    com.steadtrack.integration.spi.model.IntegrationCallContext context,
                    byte[] payload,
                    String expectedHexSignature) {
                throw new ProviderException(
                        ProviderErrorKind.CAPABILITY_MISSING,
                        "受控验签器未注入",
                        ProviderException.NO_HTTP_STATUS,
                        false,
                        null,
                        "SIGNER_NOT_READY");
            }
        };
        SecretRedactorPort redactor = injectedRedactor != null
                ? injectedRedactor : text -> text == null ? null : text;
        JsonCodecPort jsonCodec = new JsonCodecPort() {
            @Override
            public String toJson(Object value) {
                try {
                    return safeMapper.writeValueAsString(value);
                } catch (IOException ex) {
                    throw new IllegalStateException("JSON 序列化失败", ex);
                }
            }

            @Override
            public <T> T fromJson(String json, Class<T> type) {
                try {
                    return safeMapper.readValue(json, type);
                } catch (IOException ex) {
                    throw new IllegalStateException("JSON 反序列化失败", ex);
                }
            }

            @Override
            public Map<String, Object> parseObject(String json) {
                try {
                    Map<String, Object> parsed = safeMapper.readValue(json, MAP_TYPE);
                    return parsed == null ? Map.of() : new LinkedHashMap<>(parsed);
                } catch (IOException ex) {
                    throw new IllegalStateException("JSON 对象解析失败", ex);
                }
            }
        };

        return new PluginHostContext() {
            @Override
            public HttpExecutorPort httpExecutor() {
                return httpExecutor;
            }

            @Override
            public CredentialSignerPort credentialSigner() {
                return signer;
            }

            @Override
            public SecretRedactorPort secretRedactor() {
                return redactor;
            }

            @Override
            public JsonCodecPort jsonCodec() {
                return jsonCodec;
            }

            @Override
            public Clock clock() {
                return clock;
            }

            @Override
            public PluginLogger logger(String name) {
                Logger delegate = LoggerFactory.getLogger("steadtrack.plugin." + name);
                return new PluginLogger() {
                    @Override
                    public void debug(String message) {
                        delegate.debug(redactor.redact(message));
                    }

                    @Override
                    public void debug(String format, Object... args) {
                        delegate.debug(redactor.redact(org.slf4j.helpers.MessageFormatter.arrayFormat(format, args).getMessage()));
                    }

                    @Override
                    public void info(String message) {
                        delegate.info(redactor.redact(message));
                    }

                    @Override
                    public void info(String format, Object... args) {
                        delegate.info(redactor.redact(org.slf4j.helpers.MessageFormatter.arrayFormat(format, args).getMessage()));
                    }

                    @Override
                    public void warn(String message) {
                        delegate.warn(redactor.redact(message));
                    }

                    @Override
                    public void warn(String format, Object... args) {
                        delegate.warn(redactor.redact(org.slf4j.helpers.MessageFormatter.arrayFormat(format, args).getMessage()));
                    }

                    @Override
                    public void error(String message) {
                        delegate.error(redactor.redact(message));
                    }

                    @Override
                    public void error(String message, Throwable cause) {
                        delegate.error("{} ({})", redactor.redact(message), cause == null ? "" : cause.getClass().getSimpleName());
                    }
                };
            }
        };
    }

    private record ActivePluginGeneration(
            String pluginId,
            String version,
            String sha256,
            Instant loadedAt,
            Path stagingDir,
            IsolatedPf4jManager manager,
            String pf4jPluginId,
            SteadTrackProviderPlugin plugin,
            List<LoadedPluginHandle> handles) {
    }
}
