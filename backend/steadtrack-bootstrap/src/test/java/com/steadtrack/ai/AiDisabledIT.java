package com.steadtrack.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 功能开关默认关闭：STEADTRACK_AI_ENABLED 未开启时所有 AI 业务接口返回 7001（§4/§11）。
 */
class AiDisabledIT extends ApiTestSupport {

    @Test
    void aiEndpointsReturn7001WhenFeatureDisabled() {
        String token = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);

        assertDisabled(exchange("/api/v1/projects/ANY/ai-config", HttpMethod.GET,
                emptyEntity(token)));
        assertDisabled(exchange("/api/v1/projects/ANY/ai-config", HttpMethod.PUT,
                withIfMatch(Map.of("enabled", true), token)));
        assertDisabled(exchange("/api/v1/work-items/ANY-1/ai-config", HttpMethod.GET,
                emptyEntity(token)));
        assertDisabled(exchange("/api/v1/work-items/ANY-1/ai-config", HttpMethod.PUT,
                withIfMatch(Map.of("enabled", true), token)));
        assertDisabled(exchange("/api/v1/work-items/ANY-1/ai-precheck", HttpMethod.POST,
                json(token, Map.of("changeCategory", "ADD_FIELD"))));
        assertDisabled(exchange("/api/v1/work-items/ANY-1/ai-jobs", HttpMethod.POST,
                json(token, Map.of("stage", "CODING", "changeCategory", "ADD_FIELD"))));
        assertDisabled(exchange("/api/v1/work-items/ANY-1/ai-jobs?page=1&size=20",
                HttpMethod.GET, emptyEntity(token)));
        assertDisabled(exchange("/api/v1/ai-jobs/1", HttpMethod.GET, emptyEntity(token)));
        assertDisabled(exchange("/api/v1/ai-jobs/1/transfer", HttpMethod.POST,
                json(token, Map.of("targetNode", "win-gemini"))));
    }

    private void assertDisabled(ResponseEntity<String> response) {
        assertThat(response.getStatusCode()).as(response.getBody())
                .isEqualTo(HttpStatus.FORBIDDEN);
        JsonNode body = body(response);
        assertThat(body.path("code").asInt()).isEqualTo(7001);
        assertThat(body.path("message").asText()).contains("AI");
    }

    private HttpEntity<String> json(String token, Object payload) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private HttpEntity<String> withIfMatch(Object payload, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set("If-Match", "\"0\"");
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
