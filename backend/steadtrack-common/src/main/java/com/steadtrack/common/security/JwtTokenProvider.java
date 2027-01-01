// SPDX-License-Identifier: MIT
package com.steadtrack.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Component;

/**
 * access token 的签发与解析（HS256，架构设计 §5.1.1）。
 *
 * <p>载荷：{@code sub}(userId)、{@code usr}(username)、{@code adm}(systemAdmin)、
 * {@code epoch}(用户令牌纪元)、{@code jti}、{@code typ="access"}、{@code iat}、{@code exp}。</p>
 */
@Component
public class JwtTokenProvider {

    /** 令牌类型声明名。 */
    public static final String CLAIM_TYPE = "typ";

    /** access token 的类型值；refresh 串不经过本类，此值用于拒绝 refresh 冒充 access。 */
    public static final String TYPE_ACCESS = "access";

    public static final String CLAIM_USERNAME = "usr";
    public static final String CLAIM_SYSTEM_ADMIN = "adm";
    public static final String CLAIM_EPOCH = "epoch";

    /** HS256 要求密钥 ≥ 256 bit。 */
    private static final int MIN_SECRET_BYTES = 32;

    /** 进入 JJWT 解析前允许的最大令牌字符数。 */
    private static final int MAX_TOKEN_LENGTH = 4096;

    private final SecretKey key;
    private final Duration accessTtl;

    public JwtTokenProvider(JwtProperties properties) {
        String secret = properties.secret();
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "steadtrack.jwt.secret 未配置：请通过 STEADTRACK_JWT_SECRET 注入 ≥ 32 字节随机密钥");
        }
        byte[] raw = secret.getBytes(StandardCharsets.UTF_8);
        if (raw.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "steadtrack.jwt.secret 长度不足：HS256 要求 ≥ " + MIN_SECRET_BYTES + " 字节，当前 "
                            + raw.length);
        }
        this.key = Keys.hmacShaKeyFor(raw);
        this.accessTtl = properties.accessTtl() == null ? Duration.ofHours(2) : properties.accessTtl();
    }

    /**
     * 签发 access token。
     */
    public IssuedAccessToken issue(long userId, String username, boolean systemAdmin, int epoch) {
        // JWT 的 NumericDate 精度为秒：先截断到秒，保证 expiresAt 与令牌内 exp 完全一致。
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant exp = now.plus(accessTtl);
        UUID jti = UUID.randomUUID();
        String token = Jwts.builder()
                .subject(Long.toString(userId))
                .id(jti.toString())
                .claim(CLAIM_USERNAME, username)
                .claim(CLAIM_SYSTEM_ADMIN, systemAdmin)
                .claim(CLAIM_EPOCH, epoch)
                .claim(CLAIM_TYPE, TYPE_ACCESS)
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                // 显式 HS256：jjwt 的 signWith(key) 会按密钥长度自动升级到 HS384/HS512，
                // 而架构 §5.1.1 锁定 HS256，必须钉死，否则契约漂移。
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        return new IssuedAccessToken(token, jti, exp, accessTtl.toSeconds());
    }

    /**
     * 解析并校验签名/有效期/类型。
     *
     * @throws JwtException 令牌超长、格式非法、签名错误或过期
     */
    public AccessTokenClaims parse(String token) {
        if (token != null && token.length() > MAX_TOKEN_LENGTH) {
            throw new JwtException("令牌长度超过上限 " + MAX_TOKEN_LENGTH + " 字符");
        }

        // 紧凑 JWS 恰有两个分隔符；遇到第三个即可在进入 JJWT 前拒绝 JWE 等其它格式。
        if (token == null || token.chars().filter(c -> c == '.').limit(3).count() != 2) {
            throw new JwtException("JWS 必须由 3 段组成");
        }

        // 只接受 HS256：显式校验头部 alg，防止算法替换（如改为 none 或其它 HMAC 变体）。
        var parsed = Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token);
        if (!"HS256".equals(parsed.getHeader().getAlgorithm())) {
            throw new JwtException("签名算法不是 HS256");
        }
        Claims claims = parsed.getPayload();
        if (!TYPE_ACCESS.equals(claims.get(CLAIM_TYPE, String.class))) {
            throw new JwtException("令牌类型不是 access");
        }
        long userId = Long.parseLong(claims.getSubject());
        String username = claims.get(CLAIM_USERNAME, String.class);
        Boolean admin = claims.get(CLAIM_SYSTEM_ADMIN, Boolean.class);
        Integer epoch = claims.get(CLAIM_EPOCH, Integer.class);
        return new AccessTokenClaims(
                userId,
                username == null ? "" : username,
                Boolean.TRUE.equals(admin),
                epoch == null ? 0 : epoch,
                UUID.fromString(claims.getId()),
                claims.getExpiration().toInstant());
    }

    /**
     * access token 有效期（秒），用于响应体的 {@code expiresIn}。
     */
    public long accessTtlSeconds() {
        return accessTtl.toSeconds();
    }
}
