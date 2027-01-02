package com.steadtrack.apitoken;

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
import org.springframework.http.ResponseEntity;

/**
 * Agent API 令牌端到端：签发 → 使用 → scope 拒绝 → 吊销失效。
 */
class ApiTokenFlowIT extends ApiTestSupport {

    @Test
    void createUseAndRevokeApiToken() {
        String jwt = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);

        // 1. 创建只读令牌
        ResponseEntity<String> created = exchange("/api/v1/api-tokens", HttpMethod.POST,
                jsonEntity(Map.of("name", "agent-it", "scopes", List.of("project:read"),
                        "expiresInDays", 30), jwt));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode createdBody = body(created);
        assertThat(createdBody.path("code").asInt()).isZero();
        String token = createdBody.path("data").path("token").asText();
        String tokenId = createdBody.path("data").path("apiToken").path("id").asText();
        assertThat(token).startsWith("steadtrack_pat_");
        assertThat(tokenId).isNotBlank();
        // 响应不含哈希
        assertThat(created.getBody()).doesNotContain("tokenHash");

        // 2. 令牌可读项目
        ResponseEntity<String> projects = exchange("/api/v1/projects", HttpMethod.GET,
                emptyEntity(token));
        assertThat(projects.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(projects).path("code").asInt()).isZero();

        // 3. 只读令牌不能建项目（scope 拒绝，2013）
        ResponseEntity<String> denied = exchange("/api/v1/projects", HttpMethod.POST,
                jsonEntity(Map.of("key", "AGT", "name", "agent-it"), token));
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(denied).path("code").asInt()).isEqualTo(2013);

        // 4. 令牌不能管理令牌
        ResponseEntity<String> selfManage = exchange("/api/v1/api-tokens", HttpMethod.GET,
                emptyEntity(token));
        assertThat(selfManage.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(body(selfManage).path("code").asInt()).isEqualTo(2013);

        // 5. 列表只含前缀，不含明文
        ResponseEntity<String> list = exchange("/api/v1/api-tokens", HttpMethod.GET,
                emptyEntity(jwt));
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode items = body(list).path("data");
        assertThat(items.isArray()).isTrue();
        JsonNode item = items.get(0);
        assertThat(item.path("tokenPrefix").asText()).startsWith("steadtrack_pat_");
        assertThat(item.path("scopes").get(0).asText()).isEqualTo("project:read");
        assertThat(list.getBody()).doesNotContain(token);

        // 6. 吊销后立即失效（2012）
        ResponseEntity<String> revoked = exchange("/api/v1/api-tokens/" + tokenId,
                HttpMethod.DELETE, emptyEntity(jwt));
        assertThat(revoked.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<String> afterRevoke = exchange("/api/v1/projects", HttpMethod.GET,
                emptyEntity(token));
        assertThat(afterRevoke.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(afterRevoke).path("code").asInt()).isEqualTo(2012);
    }

    @Test
    void unknownTokenIsUnauthorizedAndScopeMetadataIsAvailable() {
        ResponseEntity<String> invalid = exchange("/api/v1/projects", HttpMethod.GET,
                emptyEntity("steadtrack_pat_this-token-does-not-exist-0123456789"));
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(invalid).path("code").asInt()).isEqualTo(2012);

        String jwt = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        ResponseEntity<String> scopes = exchange("/api/v1/api-tokens/scopes", HttpMethod.GET,
                emptyEntity(jwt));
        assertThat(scopes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(scopes).path("data").findValuesAsText("code")).containsExactlyInAnyOrder(
                "project:read", "project:write", "member:read", "member:write", "state:write",
                "workitem:read", "workitem:write", "comment:write", "iteration:read", "iteration:write",
                "worklog:write", "stats:read", "integration:read", "integration:write", "cicd:trigger");
    }

    @Test
    void createRejectsUnknownScope() {
        String jwt = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwt);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        HttpEntity<String> entity = new HttpEntity<>(
                "{\"name\":\"bad\",\"scopes\":[\"root:everything\"],\"expiresInDays\":30}",
                headers);
        ResponseEntity<String> response = exchange("/api/v1/api-tokens", HttpMethod.POST, entity);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(response).path("code").asInt()).isEqualTo(1001);
    }
}
