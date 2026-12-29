package com.steadtrack.user;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * 自助修改密码（{@code PATCH /api/v1/me/password}）集成测试。
 *
 * <p>会话策略：改密后递增 {@code token_epoch} 并吊销全部 refresh，其它设备立即下线；
 * 当前设备通过响应体换用新 access token，并通过 {@code Set-Cookie} 重签 refresh。</p>
 */
class PasswordChangeIT extends ApiTestSupport {

    private static final String OLD_PASSWORD = "Secret@12345";
    private static final String NEW_PASSWORD = "NewSecret@67890";

    @Test
    void changePasswordKeepsCurrentSessionAndRevokesOthers() {
        createUser("pw-ok");
        // 当前设备
        ResponseEntity<String> currentLogin = login("pw-ok", OLD_PASSWORD);
        String currentAccess = body(currentLogin).path("data").path("accessToken").asText();
        String currentCookie = refreshCookie(currentLogin);
        // 另一台设备
        ResponseEntity<String> otherLogin = login("pw-ok", OLD_PASSWORD);
        String otherAccess = body(otherLogin).path("data").path("accessToken").asText();
        String otherCookie = refreshCookie(otherLogin);
        assertThat(currentCookie).isNotNull();
        assertThat(otherCookie).isNotNull();

        ResponseEntity<String> changed = changePassword(currentAccess, OLD_PASSWORD, NEW_PASSWORD);
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = body(changed).path("data");
        String newAccess = data.path("accessToken").asText();
        assertThat(newAccess).isNotBlank().isNotEqualTo(currentAccess);
        // expiresIn 必须是 JSON 数字（全局 Long→String 规则在此被覆盖）
        assertThat(data.path("expiresIn").isNumber()).isTrue();
        assertThat(data.path("expiresIn").asLong()).isPositive();

        // 当前设备拿到新的 refresh Cookie
        String newCookie = refreshCookie(changed);
        assertThat(newCookie).isNotNull().isNotEqualTo(currentCookie);

        // 旧 access 全部立即失效（epoch 递增）
        assertAccessTokenRevoked(currentAccess);
        assertAccessTokenRevoked(otherAccess);

        // 当前设备换用新 access 后继续可用
        assertThat(exchange("/api/v1/me", HttpMethod.GET, emptyEntity(newAccess)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // 其它设备的 refresh 已吊销，无法续期
        ResponseEntity<String> otherRefresh = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(otherCookie));
        assertThat(otherRefresh.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 当前设备的新 refresh 可正常轮换
        ResponseEntity<String> currentRefresh = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(newCookie));
        assertThat(currentRefresh.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refreshCookie(currentRefresh)).isNotNull();

        // 新密码可登录，旧密码不可
        assertThat(login("pw-ok", NEW_PASSWORD).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(login("pw-ok", OLD_PASSWORD).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void wrongCurrentPasswordIsUnauthorizedAndKeepsSessions() {
        createUser("pw-wrong");
        String token = loginAccessToken("pw-wrong", OLD_PASSWORD);

        ResponseEntity<String> response = changePassword(token, "Wrong@12345", NEW_PASSWORD);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(response).path("code").asInt()).isEqualTo(2001);

        // 失败无副作用：原 access 仍可用，原密码仍可登录
        assertThat(exchange("/api/v1/me", HttpMethod.GET, emptyEntity(token)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(login("pw-wrong", OLD_PASSWORD).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void newPasswordMustDifferFromCurrent() {
        createUser("pw-same");
        String token = loginAccessToken("pw-same", OLD_PASSWORD);

        ResponseEntity<String> response = changePassword(token, OLD_PASSWORD, OLD_PASSWORD);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode json = body(response);
        assertThat(json.path("code").asInt()).isEqualTo(1001);
        assertThat(json.path("message").asText()).isEqualTo("新密码不能与当前密码相同");

        // 未改密：原 access 仍可用
        assertThat(exchange("/api/v1/me", HttpMethod.GET, emptyEntity(token)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void newPasswordLengthIsValidated() {
        createUser("pw-length");
        String token = loginAccessToken("pw-length", OLD_PASSWORD);

        // 7 位：低于下限
        ResponseEntity<String> tooShort = changePassword(token, OLD_PASSWORD, "1234567");
        assertThat(tooShort.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(tooShort).path("code").asInt()).isEqualTo(1001);

        // 129 位：超过上限
        ResponseEntity<String> tooLong = changePassword(token, OLD_PASSWORD, "A".repeat(129));
        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(body(tooLong).path("code").asInt()).isEqualTo(1001);
    }

    private ResponseEntity<String> changePassword(String token, String currentPassword,
            String newPassword) {
        return exchange("/api/v1/me/password", HttpMethod.PATCH,
                jsonEntity(Map.of("currentPassword", currentPassword, "newPassword", newPassword),
                        token));
    }

    private void assertAccessTokenRevoked(String token) {
        ResponseEntity<String> response = exchange("/api/v1/me", HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(response).path("code").asInt()).isEqualTo(2011);
    }

    private HttpEntity<String> cookieOnlyEntity(String cookie) {
        HttpHeaders headers = new HttpHeaders();
        if (cookie != null) {
            headers.add(HttpHeaders.COOKIE, cookie);
        }
        return new HttpEntity<>(headers);
    }

    /**
     * 通过管理员接口创建用户，返回用户 ID。
     */
    private long createUser(String username) {
        String adminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(Map.of(
                        "username", username,
                        "displayName", username,
                        "password", OLD_PASSWORD,
                        "systemAdmin", false), adminToken));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }
}
