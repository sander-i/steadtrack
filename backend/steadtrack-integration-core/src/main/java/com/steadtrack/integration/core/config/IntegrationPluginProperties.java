package com.steadtrack.integration.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 外部 PF4J 动态插件加载配置。
 */
@ConfigurationProperties(prefix = "steadtrack.integrations.plugins")
public class IntegrationPluginProperties {

    /** 是否启用外部目录动态插件运行时。 */
    private boolean enabled = true;

    /** 外部插件 JAR/ZIP 存放目录。 */
    private String dir = "./plugins";

    /** 是否开启严格的插件 SHA-256 摘要校验。 */
    private boolean verifyChecksum = false;

    /** 热切换/卸载时等待旧插件在途调用排空的超时秒数。 */
    private int drainTimeoutSeconds = 30;

    /** 应用启动完成后是否自动扫描并加载外部插件目录。 */
    private boolean autoLoadOnStartup = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getDir() {
        return dir;
    }

    public void setDir(String dir) {
        this.dir = dir;
    }

    public boolean isVerifyChecksum() {
        return verifyChecksum;
    }

    public void setVerifyChecksum(boolean verifyChecksum) {
        this.verifyChecksum = verifyChecksum;
    }

    public int getDrainTimeoutSeconds() {
        return drainTimeoutSeconds;
    }

    public void setDrainTimeoutSeconds(int drainTimeoutSeconds) {
        this.drainTimeoutSeconds = drainTimeoutSeconds;
    }

    public boolean isAutoLoadOnStartup() {
        return autoLoadOnStartup;
    }

    public void setAutoLoadOnStartup(boolean autoLoadOnStartup) {
        this.autoLoadOnStartup = autoLoadOnStartup;
    }
}
