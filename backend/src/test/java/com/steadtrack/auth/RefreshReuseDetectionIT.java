package com.steadtrack.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.steadtrack.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

/**
 * STEADTRACK-19 安全回归：轮换宽限期配置为 0 时，复用已吊销的 refresh 令牌
 * 仍须命中复用检测（2008）并吊销整族。
 *
 * <p>独立测试类的原因：宽限期通过环境属性注入，需要独立的 Spring 上下文；
 * 默认 30 秒宽限下的并发刷新行为见 {@link AuthFlowIT#concurrentRefreshWithSameCookieBothSucceed()}。</p>
 */
@TestPropertySource(properties = "steadtrack.jwt.refresh-grace=PT0S")
class RefreshReuseDetectionIT extends ApiTestSupport {

    @Test
    void reuseOutsideGraceRevokesWholeFamily() {
        ResponseEntity<String> loginResponse = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        String cookie = refreshCookie(loginResponse);

        ResponseEntity<String> refreshed = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(cookie));
        assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
        String rotatedCookie = refreshCookie(refreshed);
        assertThat(rotatedCookie).isNotNull().isNotEqualTo(cookie);

        // 宽限为 0：旧令牌立即重放 → 2008，整族吊销
        ResponseEntity<String> reuse = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(cookie));
        assertThat(reuse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(reuse).path("code").asInt()).isEqualTo(2008);

        // 轮换出的新令牌也因整族吊销而失效
        ResponseEntity<String> rotatedReuse = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(rotatedCookie));
        assertThat(rotatedReuse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(rotatedReuse).path("code").asInt()).isEqualTo(2008);
    }

    private HttpEntity<String> cookieOnlyEntity(String cookie) {
        HttpHeaders headers = new HttpHeaders();
        if (cookie != null) {
            headers.add(HttpHeaders.COOKIE, cookie);
        }
        return new HttpEntity<>(headers);
    }
}
