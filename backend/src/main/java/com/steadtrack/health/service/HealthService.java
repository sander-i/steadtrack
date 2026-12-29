// SPDX-License-Identifier: MIT
package com.steadtrack.health.service;

import com.steadtrack.health.dto.DependencyStatus;
import com.steadtrack.health.dto.HealthResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Service;

/**
 * 组装健康状态：服务名、状态、版本号、服务器时间与关键依赖（数据库）。
 *
 * <p>数据库检查只做连接有效性验证，不输出连接串、用户名或异常详情。</p>
 */
@Service
public class HealthService {

    /** 服务名，与接口路径 {@code /api/v1/<service>/health} 中的 service 一致。 */
    public static final String SERVICE_NAME = "steadtrack";

    public static final String STATUS_UP = "UP";
    public static final String STATUS_DOWN = "DOWN";

    private static final int DB_VALIDATION_TIMEOUT_SECONDS = 2;
    private static final Logger log = LoggerFactory.getLogger(HealthService.class);

    private final DataSource dataSource;
    private final String version;
    private final ZoneId zoneId;
    private final Clock clock;

    @Autowired
    public HealthService(DataSource dataSource, ObjectProvider<BuildProperties> buildProperties,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this(dataSource, resolveVersion(buildProperties), ZoneId.of(timezone),
                Clock.systemUTC());
    }

    HealthService(DataSource dataSource, String version, ZoneId zoneId, Clock clock) {
        this.dataSource = dataSource;
        this.version = version;
        this.zoneId = zoneId;
        this.clock = clock;
    }

    public HealthResponse check() {
        boolean databaseUp = databaseUp();
        String status = databaseUp ? STATUS_UP : STATUS_DOWN;
        return new HealthResponse(
                SERVICE_NAME,
                status,
                version,
                OffsetDateTime.now(clock.withZone(zoneId)),
                Map.of("database", new DependencyStatus(status)));
    }

    private boolean databaseUp() {
        try (Connection connection = dataSource.getConnection()) {
            return connection.isValid(DB_VALIDATION_TIMEOUT_SECONDS);
        } catch (SQLException | RuntimeException ex) {
            // 不记录连接串/账号等敏感信息，只记录异常类型与消息。
            log.warn("health database check failed type={} message={}",
                    ex.getClass().getSimpleName(), ex.getMessage());
            return false;
        }
    }

    private static String resolveVersion(ObjectProvider<BuildProperties> buildProperties) {
        BuildProperties properties = buildProperties.getIfAvailable();
        if (properties != null && properties.getVersion() != null
                && !properties.getVersion().isBlank()) {
            return properties.getVersion();
        }
        Package pkg = HealthService.class.getPackage();
        String implementationVersion = pkg == null ? null : pkg.getImplementationVersion();
        if (implementationVersion != null && !implementationVersion.isBlank()) {
            return implementationVersion;
        }
        return null;
    }
}
