package com.steadtrack.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 集成测试基类：PostgreSQL 16 容器 + 随机端口启动应用。
 *
 * <p><b>单例容器</b>：容器在类初始化时手动启动，由 JVM 关闭钩子回收，
 * 不随单个测试类启停。原因：多个测试类共享同一个 Spring {@code ApplicationContext}
 * （缓存命中），若容器随第一个类停止，后续类会拿到「连接被拒绝」。
 * 这是 Testcontainers 官方的 singleton container 模式。</p>
 *
 * <p>本机无 Docker 时整类跳过（{@code disabledWithoutDocker = true}），
 * 不会伪造迁移结果。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class PostgresTestBase {

    /** V2 注释中的开发哈希（明文 Admin@12345）。 */
    private static final String DEV_ADMIN_PASSWORD_HASH =
            "$2a$10$JirQAzj0liXHg7K7U6Rob.sx3GSgNGu3VMa4439dAxI1/wj.9oJe.";

    /** 单例容器：静态初始化即启动，进程结束由 Ryuk 回收。 */
    @SuppressWarnings("resource")
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("steadtrack")
                    .withUsername("steadtrack")
                    .withPassword("steadtrack");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void registerDataSourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostgresTestBase::jdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.placeholders.admin_password_hash",
                () -> DEV_ADMIN_PASSWORD_HASH);
        // 测试用 HS256 密钥（≥ 32 字节）；不是生产密钥。
        registry.add("steadtrack.jwt.secret",
                () -> "test-only-jwt-secret-0123456789abcdef0123456789abcdef");
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName()
                + "?options=-c%20TimeZone%3DAsia%2FShanghai";
    }
}
