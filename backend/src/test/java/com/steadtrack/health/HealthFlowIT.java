package com.steadtrack.health;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

/**
 * 健康查询接口端到端：匿名 200 结构化 JSON、429 + Retry-After、窗口后恢复。
 */
@TestPropertySource(properties = {
        "steadtrack.health.rate-limit.max-requests=2",
        "steadtrack.health.rate-limit.window=PT1S"
})
class HealthFlowIT extends ApiTestSupport {

    private static final String PATH = "/api/v1/steadtrack/health";

    @Test
    void anonymousCallReturnsStructuredJsonWithoutSensitiveConfig() {
        ResponseEntity<String> response = get("203.0.113.21");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = body(response);
        assertThat(body.path("code").asInt()).isZero();
        JsonNode data = body.path("data");
        assertThat(data.path("service").asText()).isEqualTo("steadtrack");
        assertThat(data.path("status").asText()).isEqualTo("UP");
        assertThat(data.path("version").asText()).isNotBlank();
        assertThat(OffsetDateTime.parse(data.path("serverTime").asText())).isNotNull();
        assertThat(data.path("dependencies").path("database").path("status").asText())
                .isEqualTo("UP");

        assertThat(response.getBody())
                .doesNotContain("jdbc:")
                .doesNotContainIgnoringCase("password")
                .doesNotContainIgnoringCase("secret")
                .doesNotContain("SPRING_DATASOURCE");
    }

    @Test
    void exceedingRateLimitReturns429AndRecoversAfterRetryAfter() throws Exception {
        String ip = "203.0.113.22";
        assertThat(get(ip).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(ip).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> limited = get(ip);
        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(body(limited).path("code").asInt()).isEqualTo(1005);
        String retryAfterHeader = limited.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
        assertThat(retryAfterHeader).isNotBlank();
        assertThat(Long.parseLong(retryAfterHeader)).isPositive();

        // 另一个 IP 不受影响。
        assertThat(get("203.0.113.23").getStatusCode()).isEqualTo(HttpStatus.OK);

        // 等待 Retry-After 秒后窗口恢复。
        Thread.sleep((Long.parseLong(retryAfterHeader) + 1L) * 1000L);
        assertThat(get(ip).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> get(String realIp) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Real-IP", realIp);
        return exchange(PATH, HttpMethod.GET, new HttpEntity<>(headers));
    }
}
