package com.steadtrack.integration.core.registry;

import com.steadtrack.integration.spi.SpiVersion;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * 外部插件 JAR 完整性与 SPI ABI 兼容性预检器。
 */
public final class PluginIntegrityVerifier {

    private static final String ATTR_PLUGIN_ID = "Plugin-Id";
    private static final String ATTR_PLUGIN_VERSION = "Plugin-Version";
    private static final String ATTR_PLUGIN_CLASS = "Plugin-Class";
    private static final String ATTR_PLUGIN_REQUIRES = "Plugin-Requires";

    /**
     * 插件预检元数据。
     *
     * @param jarPath 规范化 JAR 路径
     * @param pluginId 插件 ID
     * @param pluginVersion 插件版本
     * @param pluginClass 插件入口类全名
     * @param pluginRequires 声明的 SPI 兼容版本范围
     * @param sha256 文件 SHA-256 十六进制摘要
     */
    public record VerifiedPluginPackage(
            Path jarPath,
            String pluginId,
            String pluginVersion,
            String pluginClass,
            String pluginRequires,
            String sha256) {
    }

    /**
     * 校验插件 JAR 是否位于允许目录内、MANIFEST 字段齐全、SPI 版本兼容，并计算 SHA-256。
     *
     * @param pluginsDir 受信任插件根目录
     * @param jarFilePath 待校验 JAR 路径
     * @param currentSpiVersion 宿主机当前 SPI 版本
     * @return 校验通过的插件元数据
     */
    public VerifiedPluginPackage verify(Path pluginsDir, Path jarFilePath, String currentSpiVersion) {
        Path normalizedRoot = pluginsDir.toAbsolutePath().normalize();
        Path normalizedJar = jarFilePath.toAbsolutePath().normalize();
        if (!normalizedJar.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("插件路径越界，拒绝加载：" + jarFilePath);
        }
        if (!Files.isRegularFile(normalizedJar, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("插件文件不存在或非普通文件：" + normalizedJar);
        }

        String sha256 = computeSha256(normalizedJar);
        try (JarFile jar = new JarFile(normalizedJar.toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest == null) {
                throw new IllegalArgumentException("插件缺少 META-INF/MANIFEST.MF：" + normalizedJar.getFileName());
            }
            Attributes attrs = manifest.getMainAttributes();
            String pluginId = requireAttr(attrs, ATTR_PLUGIN_ID, normalizedJar);
            if (!pluginId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) {
                throw new IllegalArgumentException("无效的插件 ID");
            }
            String pluginVersion = requireAttr(attrs, ATTR_PLUGIN_VERSION, normalizedJar);
            String pluginClass = requireAttr(attrs, ATTR_PLUGIN_CLASS, normalizedJar);
            String pluginRequires = trimToNull(attrs.getValue(ATTR_PLUGIN_REQUIRES));
            if (pluginRequires == null) {
                throw new IllegalArgumentException(
                        "插件缺少 " + ATTR_PLUGIN_REQUIRES + " 声明：" + normalizedJar.getFileName());
            }
            if (!SpiVersion.isCompatible(currentSpiVersion, pluginRequires)) {
                throw new IllegalArgumentException("插件 " + pluginId + "@" + pluginVersion
                        + " 要求 SPI 版本 " + pluginRequires
                        + "，与宿主机版本 " + currentSpiVersion + " 不兼容");
            }
            String classEntry = pluginClass.replace('.', '/') + ".class";
            JarEntry entry = jar.getJarEntry(classEntry);
            if (entry == null) {
                throw new IllegalArgumentException(
                        "插件 JAR 中未找到入口类 " + pluginClass + "：" + normalizedJar.getFileName());
            }
            return new VerifiedPluginPackage(
                    normalizedJar, pluginId, pluginVersion, pluginClass, pluginRequires, sha256);
        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "读取插件 JAR 失败：" + normalizedJar.getFileName() + " - " + ex.getMessage(), ex);
        }
    }

    /**
     * 计算文件 SHA-256 十六进制小写摘要。
     *
     * @param filePath 目标文件路径
     * @return 64 位小写十六进制 SHA-256
     */
    public String computeSha256(Path filePath) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(filePath);
                    DigestInputStream dis = new DigestInputStream(in, digest)) {
                byte[] buffer = new byte[8192];
                while (dis.read(buffer) != -1) {
                    // stream through digest
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new IllegalStateException("计算插件 SHA-256 失败：" + filePath, ex);
        }
    }

    /** 校验部署方提供的同名 .jar.sha256 文件，兼容 sha256sum 输出。 */
    public void verifyChecksum(VerifiedPluginPackage pkg) {
        Path checksum = pkg.jarPath().resolveSibling(pkg.jarPath().getFileName() + ".sha256");
        try {
            if (!Files.isRegularFile(checksum, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || Files.size(checksum) > 4096
                    || !pkg.sha256().equalsIgnoreCase(Files.readString(checksum).trim().split("\\s+", 2)[0])) {
                throw new IllegalArgumentException("插件 SHA-256 校验文件缺失或摘要不匹配");
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("无法读取插件 SHA-256 校验文件", ex);
        }
    }

    private static String requireAttr(Attributes attrs, String name, Path jarPath) {
        String value = trimToNull(attrs.getValue(name));
        if (value == null) {
            throw new IllegalArgumentException("插件 MANIFEST 缺少必填项 " + name + "：" + jarPath.getFileName());
        }
        return value;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
