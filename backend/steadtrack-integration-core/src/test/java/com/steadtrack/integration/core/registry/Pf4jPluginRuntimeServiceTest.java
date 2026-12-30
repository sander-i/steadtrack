package com.steadtrack.integration.core.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.integration.core.config.IntegrationPluginProperties;
import com.steadtrack.integration.core.registry.PluginRuntimeStatus.ReloadReport;
import com.steadtrack.integration.spi.capability.ProviderDomain;
import com.steadtrack.integration.spi.exception.ProviderErrorKind;
import com.steadtrack.integration.spi.exception.ProviderException;
import com.steadtrack.integration.spi.port.KnowledgeDocProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PF4J 外部目录动态热加载与优雅排空（Graceful Drain）验证测试。
 */
class Pf4jPluginRuntimeServiceTest {

    private static final String PLUGIN_ID = "steadtrack-test-doc-plugin";
    private static final String PLUGIN_CLASS = "com.steadtrack.testplugin.TestDocPlugin";

    @TempDir
    Path tempDir;

    private Path pluginsDir;
    private ProviderRegistry registry;
    private IntegrationPluginProperties props;
    private Pf4jPluginRuntimeService runtimeService;

    @BeforeEach
    void setUp() throws IOException {
        pluginsDir = tempDir.resolve("plugins");
        Files.createDirectories(pluginsDir);

        props = new IntegrationPluginProperties();
        props.setEnabled(true);
        props.setDir(pluginsDir.toString());
        props.setDrainTimeoutSeconds(5);
        props.setAutoLoadOnStartup(false);

        registry = new ProviderRegistry();
        runtimeService = new Pf4jPluginRuntimeService(
                props, registry, new PluginIntegrityVerifier(), new ObjectMapper(), Clock.systemUTC());
    }

    @AfterEach
    void tearDown() {
        runtimeService.shutdownAll();
    }

    @Test
    void loadsHotReloadsWithGracefulDrainRejectsIncompatibleAndUnloads() throws Exception {
        Path jarPath = pluginsDir.resolve("test-doc-plugin.jar");
        buildPluginJar(jarPath, "1.0.0", ">=1.0.0 <2.0.0", "Title-v1");

        // 1. 首次从外部目录动态加载 v1.0.0
        ReloadReport first = runtimeService.reloadFromDirectory();
        assertThat(first.loadedPlugins()).containsExactly(PLUGIN_ID);
        assertThat(first.reloadedPlugins()).isEmpty();
        assertThat(first.rejectedFiles()).isEmpty();
        assertThat(first.drainedCleanly()).isTrue();

        String titleV1 = registry.executeWithLease(
                ProviderDomain.KNOWLEDGE_DOC, "testdoc", "v1", KnowledgeDocProvider.class,
                p -> p.fetchPageSummary(null, "p1").title());
        assertThat(titleV1).isEqualTo("Title-v1");

        // 2. 启动一个阻塞在 v1.0.0 中的在途调用，期间热替换 JAR 为 v1.1.0
        CountDownLatch inFlightEntered = new CountDownLatch(1);
        CountDownLatch releaseOldCall = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> oldCallFuture = executor.submit(() ->
                    registry.executeWithLease(
                            ProviderDomain.KNOWLEDGE_DOC, "testdoc", "v1", KnowledgeDocProvider.class,
                            p -> {
                                inFlightEntered.countDown();
                                try {
                                    assertThat(releaseOldCall.await(5, TimeUnit.SECONDS)).isTrue();
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                }
                                return p.fetchPageSummary(null, "p1").title();
                            }));
            assertThat(inFlightEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // 原地替换外部 JAR（验证 Windows 文件锁已被暂存代数机制规避）
            buildPluginJar(jarPath, "1.1.0", ">=1.0.0 <2.0.0", "Title-v1.1");

            // 在单独线程触发热加载，稍后释放旧调用，验证优雅排空
            ExecutorService reloadExec = Executors.newSingleThreadExecutor();
            try {
                Future<ReloadReport> reloadFuture = reloadExec.submit(runtimeService::reloadFromDirectory);
                // 等待新句柄已切入注册中心
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    String current = registry.executeWithLease(
                            ProviderDomain.KNOWLEDGE_DOC, "testdoc", "v1", KnowledgeDocProvider.class,
                            p -> p.fetchPageSummary(null, "p1").title());
                    if ("Title-v1.1".equals(current)) {
                        break;
                    }
                    Thread.sleep(20);
                }
                // 新调用立即命中 v1.1.0
                String newCallTitle = registry.executeWithLease(
                        ProviderDomain.KNOWLEDGE_DOC, "testdoc", "v1", KnowledgeDocProvider.class,
                        p -> p.fetchPageSummary(null, "p1").title());
                assertThat(newCallTitle).isEqualTo("Title-v1.1");

                // 放行旧在途调用，确认旧调用仍安全返回 v1.0.0 且热切换完全优雅排空
                releaseOldCall.countDown();
                assertThat(oldCallFuture.get(5, TimeUnit.SECONDS)).isEqualTo("Title-v1");

                ReloadReport reloadReport = reloadFuture.get(5, TimeUnit.SECONDS);
                assertThat(reloadReport.reloadedPlugins()).containsExactly(PLUGIN_ID);
                assertThat(reloadReport.rejectedFiles()).isEmpty();
                assertThat(reloadReport.drainedCleanly()).isTrue();
            } finally {
                reloadExec.shutdownNow();
            }
        } finally {
            executor.shutdownNow();
        }

        // 3. 放入不兼容 SPI ABI 版本的插件 JAR，必须被拒绝且 v1.1.0 保持在线
        Path badJar = pluginsDir.resolve("bad-abi-plugin.jar");
        buildPluginJar(badJar, "2.0.0", ">=2.0.0", "Title-v2");
        ReloadReport badReport = runtimeService.reloadFromDirectory();
        assertThat(badReport.rejectedFiles()).hasSize(1);
        assertThat(badReport.rejectedFiles().get(0)).contains("不兼容");
        assertThat(runtimeService.listPluginStatuses())
                .extracting(PluginRuntimeStatus::version)
                .containsExactly("1.1.0");
        String stillV11 = registry.executeWithLease(
                ProviderDomain.KNOWLEDGE_DOC, "testdoc", "v1", KnowledgeDocProvider.class,
                p -> p.fetchPageSummary(null, "p1").title());
        assertThat(stillV11).isEqualTo("Title-v1.1");

        // 4. 卸载插件后注册中心不再返回该 Provider
        assertThat(runtimeService.unloadPlugin(PLUGIN_ID)).isTrue();
        assertThat(runtimeService.listPluginStatuses()).isEmpty();
        assertThatThrownBy(() -> registry.executeWithLease(
                ProviderDomain.KNOWLEDGE_DOC, "testdoc", "v1", KnowledgeDocProvider.class,
                p -> p.fetchPageSummary(null, "p1")))
                .isInstanceOf(ProviderException.class)
                .extracting("kind")
                .isEqualTo(ProviderErrorKind.NOT_FOUND);
    }

    @Test
    void enforcesChecksumAndDefersShutdownWhenDrainTimesOut() throws Exception {
        props.setVerifyChecksum(true);
        props.setDrainTimeoutSeconds(0);
        Path jar = pluginsDir.resolve("doc.jar");
        buildPluginJar(jar, "1.0.0", ">=1.0.0", "One");
        assertThat(runtimeService.reloadFromDirectory().rejectedFiles()).hasSize(1);
        Path checksum = pluginsDir.resolve("doc.jar.sha256");
        Files.writeString(checksum, new PluginIntegrityVerifier().computeSha256(jar) + "  doc.jar");
        assertThat(runtimeService.reloadFromDirectory().loadedPlugins()).containsExactly(PLUGIN_ID);
        LoadedPluginHandle old = registry.listLoaded().getFirst();
        assertThat(old.getProvider().getClass().getClassLoader()).isInstanceOf(org.pf4j.PluginClassLoader.class);
        buildPluginJar(jar, "1.1.0", ">=1.0.0", "Two");
        assertThat(runtimeService.reloadFromDirectory().rejectedFiles()).hasSize(1);
        assertThat(registry.listLoaded()).containsExactly(old);
        Files.writeString(checksum, new PluginIntegrityVerifier().computeSha256(jar));
        assertThat(old.tryAcquire()).isTrue();
        try {
            assertThat(runtimeService.reloadFromDirectory().drainedCleanly()).isFalse();
            assertThat(old.isDraining()).isTrue();
            assertThat(old.tryAcquire()).isFalse();
            assertThat(registry.listLoaded().getFirst().getPluginVersion()).isEqualTo("1.1.0");
            assertThat(old.getProvider().getClass().getField("stopped").getBoolean(null)).isFalse();
        } finally {
            old.release();
        }
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).until(
                () -> old.getProvider().getClass().getField("stopped").getBoolean(null));
    }

    @Test
    void replacesMultipleRoutesTogetherAndRejectsConflictsWithoutDraining() throws Exception {
        Path jar = pluginsDir.resolve("doc.jar");
        buildPluginJar(jar, "1.0.0", ">=1.0.0", "One");
        assertThat(runtimeService.reloadFromDirectory().rejectedFiles()).isEmpty();
        LoadedPluginHandle first = registry.listLoaded().getFirst();
        var otherKey = new ProviderKey(ProviderDomain.KNOWLEDGE_DOC, "other", "v1");
        var other = new LoadedPluginHandle(PLUGIN_ID, "1", "", otherKey, first.getProvider(), null);
        registry.registerOrSwap(other);
        var replacement = new LoadedPluginHandle(PLUGIN_ID, "2", "", first.getKey(), first.getProvider(), null);
        assertThatThrownBy(() -> registry.replacePlugin(PLUGIN_ID, List.of(replacement, replacement)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(registry.listLoaded()).containsExactlyInAnyOrder(first, other);
        assertThat(first.isDraining()).isFalse();
        assertThat(registry.replacePlugin(PLUGIN_ID, List.of(replacement))).containsExactlyInAnyOrder(first, other);
        assertThat(registry.listLoaded()).containsExactly(replacement);
        assertThat(other.isDraining()).isTrue();
        assertThat(first.isDraining()).isTrue();
    }

    private void buildPluginJar(Path targetJar, String version, String requires, String titleValue)
            throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("JDK JavaCompiler must be available").isNotNull();

        Path buildDir = Files.createTempDirectory(tempDir, "plugin-build-");
        Path srcFile = buildDir.resolve("com/steadtrack/testplugin/TestDocPlugin.java");
        Files.createDirectories(srcFile.getParent());

        String source = """
                package com.steadtrack.testplugin;

                import com.steadtrack.integration.spi.capability.ProviderCapability;
                import com.steadtrack.integration.spi.capability.ProviderDescriptor;
                import com.steadtrack.integration.spi.capability.ProviderDomain;
                import com.steadtrack.integration.spi.model.ConnectionCheckResult;
                import com.steadtrack.integration.spi.model.DocPageSummary;
                import com.steadtrack.integration.spi.model.IntegrationCallContext;
                import com.steadtrack.integration.spi.plugin.IntegrationProvider;
                import com.steadtrack.integration.spi.plugin.PluginHostContext;
                import com.steadtrack.integration.spi.plugin.SteadTrackProviderPlugin;
                import com.steadtrack.integration.spi.port.KnowledgeDocProvider;
                import java.time.Instant;
                import java.util.List;
                import java.util.Optional;
                import java.util.Set;

                public class TestDocPlugin implements SteadTrackProviderPlugin {
                    private PluginHostContext ctx;
                    private boolean stopped;

                    @Override
                    public void initialize(PluginHostContext hostContext) {
                        this.ctx = hostContext;
                    }

                    @Override
                    public List<IntegrationProvider> getProviders() {
                        return List.of(new TestDocProvider());
                    }

                    @Override
                    public void shutdown() {
                        this.stopped = true;
                        TestDocProvider.stopped = true;
                    }

                    public static class TestDocProvider implements KnowledgeDocProvider {
                        public static volatile boolean stopped;
                        @Override
                        public ProviderDescriptor descriptor() {
                            return new ProviderDescriptor(
                                    ProviderDomain.KNOWLEDGE_DOC,
                                    "testdoc",
                                    "v1",
                                    "Test Doc %s",
                                    Set.of(ProviderCapability.DOC_PAGE_READ),
                                    "{}",
                                    "{}");
                        }

                        @Override
                        public ConnectionCheckResult testConnection(IntegrationCallContext callCtx) {
                            return new ConnectionCheckResult(true, "OK", "ok", Set.of(), Set.of(),
                                    Set.of(ProviderCapability.DOC_PAGE_READ), 1L);
                        }

                        @Override
                        public Optional<String> extractPageRef(String url) {
                            return Optional.ofNullable(url);
                        }

                        @Override
                        public DocPageSummary fetchPageSummary(IntegrationCallContext callCtx, String pageRef) {
                            return new DocPageSummary(pageRef, "%s", "https://example.test/" + pageRef,
                                    Instant.EPOCH);
                        }
                    }
                }
                """.formatted(version, titleValue);

        Files.writeString(srcFile, source, StandardCharsets.UTF_8);

        Path classesDir = buildDir.resolve("classes");
        Files.createDirectories(classesDir);

        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            Iterable<String> options = List.of(
                    "-d", classesDir.toString(),
                    "-classpath", System.getProperty("java.class.path"));
            var units = fileManager.getJavaFileObjects(srcFile);
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            Boolean ok = compiler.getTask(
                    new java.io.OutputStreamWriter(errBuf, StandardCharsets.UTF_8),
                    fileManager, null, options, null, units).call();
            assertThat(ok).as("compile error: " + errBuf.toString(StandardCharsets.UTF_8)).isTrue();
        }

        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.putValue("Plugin-Id", PLUGIN_ID);
        attrs.putValue("Plugin-Version", version);
        attrs.putValue("Plugin-Class", PLUGIN_CLASS);
        attrs.putValue("Plugin-Requires", requires);

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(targetJar), manifest);
                var walk = Files.walk(classesDir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String entryName = classesDir.relativize(p).toString().replace('\\', '/');
                jos.putNextEntry(new JarEntry(entryName));
                try (InputStream in = Files.newInputStream(p)) {
                    in.transferTo(jos);
                }
                jos.closeEntry();
            }
        }
    }
}
