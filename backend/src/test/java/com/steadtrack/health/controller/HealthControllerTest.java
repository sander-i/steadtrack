package com.steadtrack.health.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.steadtrack.health.config.HealthRateLimitProperties;
import com.steadtrack.health.dto.DependencyStatus;
import com.steadtrack.health.dto.HealthResponse;
import com.steadtrack.health.service.HealthRateLimiter;
import com.steadtrack.health.service.HealthService;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 控制器单测：200 结构、429 + Retry-After、按 IP 隔离、依赖不可用 503。
 */
class HealthControllerTest {

    private HealthService healthService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        healthService = mock(HealthService.class);
        HealthRateLimitProperties properties = new HealthRateLimitProperties();
        properties.setMaxRequests(2);
        properties.setWindow(Duration.ofSeconds(30));
        HealthRateLimiter limiter = new HealthRateLimiter(properties);

        ObjectMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        mockMvc = MockMvcBuilders
                .standaloneSetup(new HealthController(healthService, limiter))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @Test
    void returnsStructuredHealthJson() throws Exception {
        when(healthService.check()).thenReturn(upResponse());

        mockMvc.perform(get("/api/v1/steadtrack/health").header("X-Real-IP", "198.51.100.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.service").value("steadtrack"))
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.version").value("0.1.0-SNAPSHOT"))
                .andExpect(jsonPath("$.data.serverTime")
                        .value("2026-12-17T08:00:00+08:00"))
                .andExpect(jsonPath("$.data.dependencies.database.status").value("UP"));
    }

    @Test
    void returns429WithRetryAfterAndIsolatesByClientIp() throws Exception {
        when(healthService.check()).thenReturn(upResponse());

        mockMvc.perform(get("/api/v1/steadtrack/health").header("X-Real-IP", "198.51.100.2"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/steadtrack/health").header("X-Real-IP", "198.51.100.2"))
                .andExpect(status().isOk());
        var limited = mockMvc.perform(get("/api/v1/steadtrack/health")
                        .header("X-Real-IP", "198.51.100.2"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value(1005))
                .andExpect(jsonPath("$.message").value("请求频率过高"))
                .andReturn();
        long retryAfter = Long.parseLong(limited.getResponse().getHeader("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 30L);

        // 另一个 IP 有独立额度。
        mockMvc.perform(get("/api/v1/steadtrack/health").header("X-Real-IP", "198.51.100.3"))
                .andExpect(status().isOk());
    }

    @Test
    void fallsBackToRemoteAddressWhenRealIpMissing() throws Exception {
        when(healthService.check()).thenReturn(upResponse());

        mockMvc.perform(get("/api/v1/steadtrack/health"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/steadtrack/health"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/steadtrack/health"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void returns503WhenDependencyIsDown() throws Exception {
        HealthResponse down = new HealthResponse("steadtrack", "DOWN", "0.1.0-SNAPSHOT",
                OffsetDateTime.parse("2026-12-17T08:00:00+08:00"),
                Map.of("database", new DependencyStatus("DOWN")));
        when(healthService.check()).thenReturn(down);

        mockMvc.perform(get("/api/v1/steadtrack/health").header("X-Real-IP", "198.51.100.4"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(1007))
                .andExpect(jsonPath("$.data.status").value("DOWN"))
                .andExpect(jsonPath("$.data.dependencies.database.status").value("DOWN"));
    }

    private static HealthResponse upResponse() {
        return new HealthResponse("steadtrack", "UP", "0.1.0-SNAPSHOT",
                OffsetDateTime.parse("2026-12-17T08:00:00+08:00"),
                Map.of("database", new DependencyStatus("UP")));
    }
}
