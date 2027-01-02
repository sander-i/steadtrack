package com.steadtrack.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.steadtrack.common.api.ErrorCode;
import jakarta.servlet.FilterChain;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link JwtAuthenticationFilter} 的 MDC 行为单测（架构设计 §9.4）。
 */
class JwtAuthenticationFilterTest {

    private static final String SECRET = "unit-test-secret-0123456789abcdef0123456789abcdef";

    private final JwtTokenProvider provider =
            new JwtTokenProvider(new JwtProperties(SECRET, Duration.ofHours(2), Duration.ofDays(7)));
    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void writesUserIdToMdcAndClearsAfterChain() throws Exception {
        String token = provider.issue(42L, "alice", false, 0).token();
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                new AllowAllPort(), new InvalidApiTokenPort(), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();

        String[] seenInChain = new String[1];
        FilterChain chain = (req, res) -> seenInChain[0] = MDC.get("userId");

        filter.doFilter(request, response, chain);

        assertThat(seenInChain[0]).isEqualTo("42");
        assertThat(MDC.get("userId")).isNull();
    }

    @Test
    void doesNotWriteUserIdWhenTokenMissing() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                new AllowAllPort(), new InvalidApiTokenPort(), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        String[] seenInChain = new String[1];
        FilterChain chain = (req, res) -> seenInChain[0] = MDC.get("userId");

        filter.doFilter(request, response, chain);

        assertThat(seenInChain[0]).isNull();
        assertThat(MDC.get("userId")).isNull();
    }

    @Test
    void revokedTokenWrites401AndDoesNotSetUserId() throws Exception {
        String token = provider.issue(7L, "bob", false, 0).token();
        assertTokenRejected(token, new RevokedPort(), ErrorCode.ACCESS_TOKEN_REVOKED);
    }

    @Test
    void fiveSegmentJweIsRejectedAsInvalid() throws Exception {
        assertTokenRejected("header.key.iv.ciphertext.tag", new AllowAllPort(),
                ErrorCode.ACCESS_TOKEN_INVALID);
    }

    @Test
    void oversizedSignedTokenIsRejectedAsInvalid() throws Exception {
        String token = provider.issue(7L, "x".repeat(4096), false, 0).token();
        assertThat(token.length()).isGreaterThan(4096);
        assertTokenRejected(token, new AllowAllPort(), ErrorCode.ACCESS_TOKEN_INVALID);
    }

    private void assertTokenRejected(String token, TokenRevocationPort revocationPort,
            ErrorCode expectedError) throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                revocationPort, new InvalidApiTokenPort(), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        try (var mdc = mockStatic(MDC.class, CALLS_REAL_METHODS)) {
            filter.doFilter(request, response, chain);
            mdc.verify(() -> MDC.put(eq("userId"), any()), never());
        }

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.getContentAsString()).path("code").asInt())
                .isEqualTo(expectedError.code());
        assertThat(chain.getRequest()).isNull();
        assertThat(MDC.get("userId")).isNull();
    }

    @Test
    void apiTokenWithAllowedScopeAuthenticatesAsUser() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                new AllowAllPort(), raw -> new ApiTokenIdentity(9L, "agent", false,
                        Set.of(ApiTokenScope.WORKITEM_READ.code())), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/api/v1/projects/PAY/work-items");
        request.addHeader("Authorization", "Bearer " + ApiTokenAuthenticationPort.PREFIX + "abc");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean[] reached = {false};
        FilterChain chain = (req, res) -> {
            reached[0] = true;
            assertThat(MDC.get("userId")).isEqualTo("9");
        };

        filter.doFilter(request, response, chain);

        assertThat(reached[0]).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(MDC.get("userId")).isNull();
    }

    @Test
    void legacyStrideApiTokenAuthenticatesAsUser() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                new AllowAllPort(), raw -> new ApiTokenIdentity(9L, "agent", false,
                        Set.of(ApiTokenScope.WORKITEM_READ.code())), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/api/v1/projects/PAY/work-items");
        request.addHeader("Authorization",
                "Bearer " + ApiTokenAuthenticationPort.LEGACY_PREFIX + "abc");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean[] reached = {false};
        FilterChain chain = (req, res) -> reached[0] = true;

        filter.doFilter(request, response, chain);

        assertThat(reached[0]).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void apiTokenWithoutMatchingScopeIsForbidden() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                new AllowAllPort(), raw -> new ApiTokenIdentity(9L, "agent", false,
                        Set.of(ApiTokenScope.PROJECT_READ.code())), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/api/v1/projects/PAY/work-items");
        request.addHeader("Authorization", "Bearer " + ApiTokenAuthenticationPort.PREFIX + "abc");
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean[] reached = {false};
        FilterChain chain = (req, res) -> reached[0] = true;

        filter.doFilter(request, response, chain);

        assertThat(reached[0]).isFalse();
        assertThat(response.getStatus())
                .isEqualTo(ErrorCode.API_TOKEN_SCOPE_INSUFFICIENT.httpStatus());
    }

    @Test
    void invalidApiTokenWrites401() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(provider,
                new AllowAllPort(), new InvalidApiTokenPort(), objectMapper);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + ApiTokenAuthenticationPort.PREFIX + "bad");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> { });

        assertThat(response.getStatus()).isEqualTo(ErrorCode.API_TOKEN_INVALID.httpStatus());
    }

    private static final class InvalidApiTokenPort implements ApiTokenAuthenticationPort {
        @Override
        public ApiTokenIdentity authenticate(String rawToken) {
            throw new com.steadtrack.common.web.BusinessException(ErrorCode.API_TOKEN_INVALID);
        }
    }

    private static final class AllowAllPort implements TokenRevocationPort {
        @Override
        public boolean isRevoked(UUID jti) {
            return false;
        }

        @Override
        public int epochOf(long userId) {
            return 0;
        }
    }

    private static final class RevokedPort implements TokenRevocationPort {
        @Override
        public boolean isRevoked(UUID jti) {
            return true;
        }

        @Override
        public int epochOf(long userId) {
            return 0;
        }
    }
}
