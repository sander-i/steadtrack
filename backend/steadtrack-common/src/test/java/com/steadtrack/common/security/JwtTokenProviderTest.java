package com.steadtrack.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.SignatureException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link JwtTokenProvider} 单元测试。
 */
class JwtTokenProviderTest {

    private static final String SECRET = "unit-test-secret-0123456789abcdef0123456789abcdef";

    private JwtTokenProvider provider() {
        return new JwtTokenProvider(new JwtProperties(SECRET, Duration.ofHours(2), Duration.ofDays(7)));
    }

    @Test
    void issuedTokenRoundTrips() {
        JwtTokenProvider provider = provider();
        IssuedAccessToken issued = provider.issue(42L, "alice", true, 3);

        AccessTokenClaims claims = provider.parse(issued.token());

        assertThat(claims.userId()).isEqualTo(42L);
        assertThat(claims.username()).isEqualTo("alice");
        assertThat(claims.systemAdmin()).isTrue();
        assertThat(claims.epoch()).isEqualTo(3);
        assertThat(claims.jti()).isEqualTo(issued.jti());
        assertThat(claims.expiresAt()).isEqualTo(issued.expiresAt());
        assertThat(claims.toPrincipal().systemAdmin()).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "a", "a.b", "a.b.c.", "a.b.c.d", "a.b.c.d.e.f",
            "header.key.iv.ciphertext.tag", "header..iv.ciphertext.tag"
    })
    void rejectsNonThreeSegmentTokensBeforeParsing(String token) {
        JwtTokenProvider provider = provider();
        try (var jwts = mockStatic(Jwts.class)) {
            assertThatThrownBy(() -> provider.parse(token)).isExactlyInstanceOf(JwtException.class);
            jwts.verifyNoInteractions();
        }
    }

    @Test
    void acceptsSignedTokenAtLengthLimit() {
        JwtTokenProvider provider = provider();
        // 用 ASCII 用户名将这组声明签发出的 HS256 令牌填至 4096 字符。
        String username = "a".repeat(2887);
        String token = provider.issue(1L, username, false, 0).token();

        assertThat(token).hasSize(4096);
        assertThat(provider.parse(token).username()).isEqualTo(username);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.b.", "a.b.c.d."})
    void rejectsOversizedTokensBeforeParsing(String prefix) {
        JwtTokenProvider provider = provider();
        String token = prefix + "x".repeat(4097 - prefix.length());

        try (var jwts = mockStatic(Jwts.class)) {
            assertThatThrownBy(() -> provider.parse(token))
                    .isExactlyInstanceOf(JwtException.class)
                    .hasMessageContaining("4096");
            jwts.verifyNoInteractions();
        }
    }

    @Test
    void tokenSignedWithOtherSecretIsRejected() {
        String token = provider().issue(1L, "bob", false, 0).token();
        JwtTokenProvider other = new JwtTokenProvider(new JwtProperties(
                "another-secret-0123456789abcdef0123456789abcdef", Duration.ofHours(2),
                Duration.ofDays(7)));

        assertThatThrownBy(() -> other.parse(token)).isInstanceOf(SignatureException.class);
    }

    @Test
    void expiredTokenIsRejected() {
        JwtTokenProvider negativeTtl = new JwtTokenProvider(
                new JwtProperties(SECRET, Duration.ofSeconds(-10), Duration.ofDays(7)));
        String token = negativeTtl.issue(1L, "bob", false, 0).token();

        assertThatThrownBy(() -> provider().parse(token)).isInstanceOf(ExpiredJwtException.class);
    }

    @Test
    void blankSecretFailsFast() {
        assertThatThrownBy(() -> new JwtTokenProvider(
                new JwtProperties("", Duration.ofHours(2), Duration.ofDays(7))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STEADTRACK_JWT_SECRET");
    }

    @Test
    void shortSecretFailsFast() {
        assertThatThrownBy(() -> new JwtTokenProvider(
                new JwtProperties("too-short", Duration.ofHours(2), Duration.ofDays(7))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("长度不足");
    }

    @Test
    void accessTtlSecondsReflectsConfiguration() {
        assertThat(provider().accessTtlSeconds()).isEqualTo(7200L);
    }

    /**
     * 架构 §5.1.1 锁定 HS256；jjwt 会按密钥长度自动升级算法，必须钉死。
     */
    @Test
    void tokenHeaderAlgorithmIsHs256() {
        String token = provider().issue(1L, "alice", false, 0).token();
        String header = new String(
                java.util.Base64.getUrlDecoder().decode(token.split("\\.")[0]),
                java.nio.charset.StandardCharsets.UTF_8);

        assertThat(header).contains("\"alg\":\"HS256\"");
    }
}
