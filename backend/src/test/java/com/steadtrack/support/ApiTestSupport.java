package com.steadtrack.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 集成测试 HTTP 辅助：统一信封解析、登录、带 token 请求。
 */
public abstract class ApiTestSupport extends PostgresTestBase {

    /** V2 种子管理员明文密码。 */
    protected static final String ADMIN_USERNAME = "admin";
    protected static final String ADMIN_PASSWORD = "Admin@12345";

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    /**
     * 直接读取响应体为 JsonNode。
     */
    protected JsonNode body(ResponseEntity<String> response) {
        try {
            return objectMapper.readTree(response.getBody());
        } catch (Exception ex) {
            throw new IllegalStateException("响应体不是合法 JSON: " + response.getBody(), ex);
        }
    }

    /**
     * 登录并返回响应（含 Set-Cookie）。
     */
    protected ResponseEntity<String> login(String username, String password) {
        return restTemplate.postForEntity("/api/v1/auth/login",
                jsonEntity(Map.of("username", username, "password", password), null), String.class);
    }

    /**
     * 登录并返回 access token。
     */
    protected String loginAccessToken(String username, String password) {
        ResponseEntity<String> response = login(username, password);
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("登录失败: " + response.getStatusCode() + " "
                    + response.getBody());
        }
        return body(response).path("data").path("accessToken").asText();
    }

    /**
     * 取登录响应中的 steadtrack_rt Cookie（name=value 形式）。
     */
    protected String refreshCookie(ResponseEntity<String> response) {
        List<String> cookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        if (cookies == null) {
            return null;
        }
        for (String cookie : cookies) {
            if (cookie.startsWith("steadtrack_rt=")) {
                return cookie.substring(0, cookie.indexOf(';'));
            }
        }
        return null;
    }

    protected HttpEntity<String> jsonEntity(Object payload, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        try {
            return new HttpEntity<>(objectMapper.writeValueAsString(payload), headers);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    protected HttpEntity<String> emptyEntity(String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return new HttpEntity<>(headers);
    }

    protected ResponseEntity<String> exchange(String url, HttpMethod method, HttpEntity<String> entity) {
        return restTemplate.exchange(url, method, entity, String.class);
    }
}
