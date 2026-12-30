package com.steadtrack.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.steadtrack.support.ApiTestSupport;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * FR-AUTH-01 / 02 / 03 集成测试（P1 出口）。
 */
class AuthFlowIT extends ApiTestSupport {

    @Test
    void loginIssuesAccessTokenAndRefreshCookie() {
        ResponseEntity<String> response = login(ADMIN_USERNAME, ADMIN_PASSWORD);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = body(response);
        assertThat(json.path("code").asInt()).isZero();
        assertThat(json.path("data").path("accessToken").asText()).isNotBlank();
        // expiresIn 必须是 JSON 数字（全局 Long→String 规则在此被覆盖）
        assertThat(json.path("data").path("expiresIn").isNumber()).isTrue();
        assertThat(json.path("data").path("expiresIn").asLong()).isEqualTo(7200L);
        assertThat(json.path("data").path("user").path("username").asText()).isEqualTo("admin");
        assertThat(json.path("data").path("user").path("systemAdmin").asBoolean()).isTrue();
        // refresh 不出现在 body
        assertThat(response.getBody()).doesNotContain("refreshToken");

        String setCookie = String.join(";", response.getHeaders().getOrDefault(HttpHeaders.SET_COOKIE,
                java.util.List.of()));
        assertThat(setCookie).contains("steadtrack_rt=")
                .contains("HttpOnly")
                .contains("SameSite=Strict")
                .contains("Path=/api/v1/auth");
        // 会话提示 Cookie：非 HttpOnly、Path=/，供前端免探测刷新
        assertThat(setCookie).contains("steadtrack_rt_hint=1")
                .contains("Path=/");
    }

    @Test
    void wrongPasswordIsUnauthorized() {
        ResponseEntity<String> response = login(ADMIN_USERNAME, "definitely-wrong");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(response).path("code").asInt()).isEqualTo(2001);
    }

    @Test
    void logoutRevokesAccessTokenImmediately() {
        ResponseEntity<String> loginResponse = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        String accessToken = body(loginResponse).path("data").path("accessToken").asText();
        String cookie = refreshCookie(loginResponse);

        // 登出前可用
        ResponseEntity<String> meBefore = exchange("/api/v1/me", HttpMethod.GET,
                emptyEntity(accessToken));
        assertThat(meBefore.getStatusCode()).isEqualTo(HttpStatus.OK);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.add(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> logout = exchange("/api/v1/auth/logout", HttpMethod.POST,
                new HttpEntity<>(headers));
        assertThat(logout.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        String logoutCookies = String.join(";", logout.getHeaders()
                .getOrDefault(HttpHeaders.SET_COOKIE, java.util.List.of()));
        assertThat(logoutCookies).contains("steadtrack_rt_hint=").contains("Max-Age=0");

        // 登出后同一 access token 立即 401（黑名单）
        ResponseEntity<String> meAfter = exchange("/api/v1/me", HttpMethod.GET,
                emptyEntity(accessToken));
        assertThat(meAfter.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(meAfter).path("code").asInt()).isEqualTo(2011);

        // 旧 refresh 也不可用
        ResponseEntity<String> refresh = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(cookie));
        assertThat(refresh.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void refreshRotatesTokenAndIssuesNewAccess() {
        ResponseEntity<String> loginResponse = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        String cookie = refreshCookie(loginResponse);
        String firstAccess = body(loginResponse).path("data").path("accessToken").asText();

        ResponseEntity<String> refreshed = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(cookie));
        assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
        String secondAccess = body(refreshed).path("data").path("accessToken").asText();
        assertThat(secondAccess).isNotBlank().isNotEqualTo(firstAccess);
        String rotatedCookie = refreshCookie(refreshed);
        assertThat(rotatedCookie).isNotNull().isNotEqualTo(cookie);

        // STEADTRACK-19：宽限期内的旧令牌重放视为并发刷新 → 200，补发 access，
        // 但不更新 refresh Cookie（浏览器保留轮换后的新令牌）。
        ResponseEntity<String> replay = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(cookie));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(replay).path("code").asInt()).isZero();
        assertThat(body(replay).path("data").path("accessToken").asText()).isNotBlank();
        assertThat(refreshCookie(replay)).isNull();

        // 宽限重放不影响邀请链：轮换后的新令牌继续可用
        ResponseEntity<String> next = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                cookieOnlyEntity(rotatedCookie));
        assertThat(next.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refreshCookie(next)).isNotNull().isNotEqualTo(rotatedCookie);
    }

    /**
     * STEADTRACK-19：同一 refresh Cookie 并发刷新（多标签同时刷新）时，
     * 两次都必须成功，不能触发复用检测吊销整族。
     */
    @Test
    void concurrentRefreshWithSameCookieBothSucceed() throws Exception {
        ResponseEntity<String> loginResponse = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        String cookie = refreshCookie(loginResponse);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(1);
            Callable<ResponseEntity<String>> call = () -> {
                ready.await();
                return exchange("/api/v1/auth/refresh", HttpMethod.POST,
                        cookieOnlyEntity(cookie));
            };
            Future<ResponseEntity<String>> first = pool.submit(call);
            Future<ResponseEntity<String>> second = pool.submit(call);
            ready.countDown();

            ResponseEntity<String> responseA = first.get(10, TimeUnit.SECONDS);
            ResponseEntity<String> responseB = second.get(10, TimeUnit.SECONDS);

            assertThat(responseA.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(responseB.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(body(responseA).path("code").asInt()).isZero();
            assertThat(body(responseB).path("code").asInt()).isZero();
            // 恰有一个响应写入新 refresh Cookie；另一个是宽限重放
            int cookies = (refreshCookie(responseA) == null ? 0 : 1)
                    + (refreshCookie(responseB) == null ? 0 : 1);
            assertThat(cookies).isEqualTo(1);

            // 后续刷新仍正常（整族未被吊销）
            String latestCookie = refreshCookie(responseA) != null
                    ? refreshCookie(responseA) : refreshCookie(responseB);
            ResponseEntity<String> refreshed = exchange("/api/v1/auth/refresh", HttpMethod.POST,
                    cookieOnlyEntity(latestCookie));
            assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void fiveFailuresLockAccountFor15Minutes() {
        String username = "lock-target";
        createUser(username);

        for (int i = 0; i < 4; i++) {
            ResponseEntity<String> failure = login(username, "wrong-password");
            assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        // 第 5 次失败：本次仍 401
        ResponseEntity<String> fifth = login(username, "wrong-password");
        assertThat(fifth.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 第 6 次：423 + 剩余秒数
        ResponseEntity<String> locked = login(username, "wrong-password");
        assertThat(locked.getStatusCode()).isEqualTo(HttpStatus.LOCKED);
        JsonNode json = body(locked);
        assertThat(json.path("code").asInt()).isEqualTo(2003);
        assertThat(json.path("data").path("retryAfterSeconds").isNumber()).isTrue();
        assertThat(json.path("data").path("retryAfterSeconds").asLong()).isGreaterThan(0L);

        // 锁定期内即使密码正确也 423
        ResponseEntity<String> correctWhileLocked = login(username, "Secret@12345");
        assertThat(correctWhileLocked.getStatusCode()).isEqualTo(HttpStatus.LOCKED);
    }

    @Test
    void disabledUserCannotLoginAndOldTokenDies() {
        long userId = createUser("to-disable");
        String token = loginAccessToken("to-disable", "Secret@12345");
        assertThat(exchange("/api/v1/me", HttpMethod.GET, emptyEntity(token)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        String adminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        ResponseEntity<String> disabled = exchange("/api/v1/users/" + userId, HttpMethod.PATCH,
                jsonEntity(Map.of("status", "DISABLED"), adminToken));
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 旧 access token 立即失效（epoch 递增）
        ResponseEntity<String> meAfter = exchange("/api/v1/me", HttpMethod.GET,
                emptyEntity(token));
        assertThat(meAfter.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(meAfter).path("code").asInt()).isEqualTo(2011);

        // 无法再登录
        assertThat(login("to-disable", "Secret@12345").getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void cannotDisableSelf() {
        String adminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        long adminId = body(exchange("/api/v1/me", HttpMethod.GET, emptyEntity(adminToken)))
                .path("data").path("id").asLong();

        ResponseEntity<String> response = exchange("/api/v1/users/" + adminId, HttpMethod.PATCH,
                jsonEntity(Map.of("status", "DISABLED"), adminToken));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(response).path("code").asInt()).isEqualTo(2021);
    }

    @Test
    void nonAdminCannotListUsers() {
        long userId = createUser("plain-user");
        String token = loginAccessToken("plain-user", "Secret@12345");

        ResponseEntity<String> response = exchange("/api/v1/users", HttpMethod.GET,
                emptyEntity(token));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(userId).isPositive();
    }

    @Test
    void profileUpdateTakesEffectImmediately() {
        createUser("profile-user");
        String token = loginAccessToken("profile-user", "Secret@12345");

        ResponseEntity<String> updated = exchange("/api/v1/me", HttpMethod.PATCH,
                jsonEntity(Map.of("displayName", "新昵称", "email", "new@steadtrack.local"), token));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(updated).path("data").path("displayName").asText()).isEqualTo("新昵称");

        ResponseEntity<String> me = exchange("/api/v1/me", HttpMethod.GET, emptyEntity(token));
        assertThat(body(me).path("data").path("displayName").asText()).isEqualTo("新昵称");
        assertThat(body(me).path("data").path("email").asText()).isEqualTo("new@steadtrack.local");
    }

    /** FR-USER-02：头像 URL 可写、可在 /me 与用户列表读回；空串清空。 */
    @Test
    void profileAvatarIsWritableReadableAndClearable() {
        createUser("avatar-user");
        String token = loginAccessToken("avatar-user", "Secret@12345");
        String avatar = "https://cdn.example.com/avatars/avatar-user.png";

        ResponseEntity<String> updated = exchange("/api/v1/me", HttpMethod.PATCH,
                jsonEntity(Map.of("avatarUrl", avatar), token));
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(updated).path("data").path("avatarUrl").asText()).isEqualTo(avatar);

        ResponseEntity<String> me = exchange("/api/v1/me", HttpMethod.GET, emptyEntity(token));
        assertThat(body(me).path("data").path("avatarUrl").asText()).isEqualTo(avatar);

        // 管理员用户列表也能读到该头像（列表页实时生效的数据来源）
        String adminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        ResponseEntity<String> users = exchange("/api/v1/users?keyword=avatar-user",
                HttpMethod.GET, emptyEntity(adminToken));
        assertThat(users.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode list = body(users).path("data").path("list");
        assertThat(list.isArray()).isTrue();
        assertThat(list.get(0).path("avatarUrl").asText()).isEqualTo(avatar);

        // 空串清空头像
        ResponseEntity<String> cleared = exchange("/api/v1/me", HttpMethod.PATCH,
                jsonEntity(Map.of("avatarUrl", ""), token));
        assertThat(cleared.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(cleared).path("data").path("avatarUrl").isNull()).isTrue();
    }

    @Test
    void createUserRejectsDuplicateUsername() {
        String adminToken = loginAccessToken(ADMIN_USERNAME, ADMIN_PASSWORD);
        Map<String, Object> payload = Map.of(
                "username", "dup-user",
                "displayName", "重复用户",
                "password", "Secret@12345",
                "systemAdmin", false);

        assertThat(exchange("/api/v1/users", HttpMethod.POST, jsonEntity(payload, adminToken))
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> second = exchange("/api/v1/users", HttpMethod.POST,
                jsonEntity(payload, adminToken));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(body(second).path("code").asInt()).isEqualTo(2010);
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
                        "password", "Secret@12345",
                        "systemAdmin", false), adminToken));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return body(response).path("data").path("id").asLong();
    }
}
