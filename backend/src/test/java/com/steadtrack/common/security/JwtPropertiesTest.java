package com.steadtrack.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

class JwtPropertiesTest {

    @Test
    void bindsFromConfigurationProperties() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("steadtrack.jwt.secret", "secret-value")
                .withProperty("steadtrack.jwt.access-ttl", "PT2H")
                .withProperty("steadtrack.jwt.refresh-ttl", "P7D");

        JwtProperties properties = Binder.get(environment)
                .bind("steadtrack.jwt", JwtProperties.class)
                .orElseThrow(() -> new AssertionError("steadtrack.jwt 未绑定"));

        assertThat(properties.secret()).isEqualTo("secret-value");
        assertThat(properties.accessTtl()).isEqualTo(Duration.ofHours(2));
        assertThat(properties.refreshTtl()).isEqualTo(Duration.ofDays(7));
    }
}