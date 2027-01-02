package com.steadtrack.health.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.steadtrack.health.dto.HealthResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * 健康状态组装单测：数据库可用/不可用、版本号与服务器时区。
 */
class HealthServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-17T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void reportsUpWithDependenciesVersionAndServerTime() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(true);
        HealthService service = new HealthService(dataSource, "1.2.3",
                ZoneId.of("Asia/Shanghai"), FIXED_CLOCK);

        HealthResponse response = service.check();

        assertThat(response.service()).isEqualTo("steadtrack");
        assertThat(response.status()).isEqualTo("UP");
        assertThat(response.version()).isEqualTo("1.2.3");
        assertThat(response.serverTime())
                .isEqualTo(OffsetDateTime.parse("2026-12-17T08:00:00+08:00"));
        assertThat(response.dependencies().get("database").status()).isEqualTo("UP");
        verify(connection).close();
    }

    @Test
    void reportsDownWhenDatabaseConnectionFails() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("connection refused"));
        HealthService service = new HealthService(dataSource, null,
                ZoneId.of("Asia/Shanghai"), FIXED_CLOCK);

        HealthResponse response = service.check();

        assertThat(response.status()).isEqualTo("DOWN");
        assertThat(response.version()).isNull();
        assertThat(response.dependencies().get("database").status()).isEqualTo("DOWN");
    }

    @Test
    void reportsDownWhenConnectionIsNotValid() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(false);
        HealthService service = new HealthService(dataSource, "1.2.3",
                ZoneId.of("Asia/Shanghai"), FIXED_CLOCK);

        HealthResponse response = service.check();

        assertThat(response.status()).isEqualTo("DOWN");
        assertThat(response.dependencies().get("database").status()).isEqualTo("DOWN");
    }

    @Test
    void reportsDownWhenDataSourceThrowsRuntimeException() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new IllegalStateException("pool exhausted"));
        HealthService service = new HealthService(dataSource, "1.2.3",
                ZoneId.of("Asia/Shanghai"), FIXED_CLOCK);

        assertThat(service.check().status()).isEqualTo("DOWN");
    }
}
