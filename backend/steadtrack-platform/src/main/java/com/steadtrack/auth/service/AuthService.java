// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.auth.dto.AuthUserView;
import com.steadtrack.auth.dto.TokenResponse;
import com.steadtrack.auth.repository.AccessTokenBlacklistMapper;
import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.AccessTokenClaims;
import com.steadtrack.common.security.IssuedAccessToken;
import com.steadtrack.common.security.JwtTokenProvider;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录、刷新、登出（架构设计 §5.1.3 ~ §5.1.5）。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserQueryPort userQueryPort;
    private final LoginAttemptService loginAttemptService;
    private final RefreshTokenService refreshTokenService;
    private final JwtTokenProvider tokenProvider;
    private final AccessTokenBlacklistMapper blacklistMapper;
    private final PasswordEncoder passwordEncoder;
    private final ZoneId zoneId;

    public AuthService(UserQueryPort userQueryPort, LoginAttemptService loginAttemptService,
            RefreshTokenService refreshTokenService, JwtTokenProvider tokenProvider,
            AccessTokenBlacklistMapper blacklistMapper, PasswordEncoder passwordEncoder,
            @Value("${steadtrack.timezone:Asia/Shanghai}") String timezone) {
        this.userQueryPort = userQueryPort;
        this.loginAttemptService = loginAttemptService;
        this.refreshTokenService = refreshTokenService;
        this.tokenProvider = tokenProvider;
        this.blacklistMapper = blacklistMapper;
        this.passwordEncoder = passwordEncoder;
        this.zoneId = ZoneId.of(timezone);
    }

    /**
     * 登录：锁定检查 → BCrypt 校验 → 失败计数 / 成功清除 → 签发 access + refresh。
     */
    @Transactional
    public LoginResult login(String username, String password, String userAgent, String ip) {
        loginAttemptService.assertNotLocked(username);

        UserAuthSnapshot user = userQueryPort.findByUsername(username);
        // 不存在 / 已停用 / 密码错误统一 401，不区分（防用户名枚举）
        if (user == null || !user.active()
                || !passwordEncoder.matches(password, user.passwordHash())) {
            boolean lockedNow = loginAttemptService.onFailure(username, ip);
            if (lockedNow) {
                log.warn("账号触发锁定 username={} ip={}", username, ip);
            }
            throw new BusinessException(ErrorCode.BAD_CREDENTIALS);
        }

        loginAttemptService.onSuccess(username);
        return issuePair(user, userAgent, ip);
    }

    /**
     * 刷新：校验并轮换 refresh，签发新 access（epoch 取当前值）。
     *
     * <p>刻意不加 {@code @Transactional}：轮换由 {@link RefreshTokenService} 用
     * {@code REQUIRES_NEW} 独立提交；外层事务的 MyBatis 一级缓存会让并发轮换失败后的
     * 重读拿到旧行（revoked_at 仍为 NULL），从而误判为 2007 而不是走宽限判定（STEADTRACK-19）。</p>
     */
    public LoginResult refresh(String rawRefreshToken, String userAgent, String ip) {
        RefreshTokenService.RotatedRefreshToken rotated =
                refreshTokenService.rotate(rawRefreshToken, userAgent, ip);
        UserAuthSnapshot user = rotated.user();
        IssuedAccessToken access = tokenProvider.issue(user.id(), user.username(),
                user.systemAdmin(), user.tokenEpoch());
        TokenResponse body = new TokenResponse(access.token(), access.expiresIn(), toView(user));
        return new LoginResult(body, rotated.raw(), refreshTokenService.ttlSeconds());
    }

    /**
     * 登出：吊销 refresh + 写 access 黑名单（幂等）。
     *
     * @param rawRefreshToken Cookie 中的 refresh 明文，可为 null
     * @param claims          当前 access token 载荷，可为 null（无 Authorization 头）
     */
    @Transactional
    public void logout(String rawRefreshToken, AccessTokenClaims claims) {
        refreshTokenService.revokeForLogout(rawRefreshToken);
        if (claims != null) {
            blacklistMapper.insertIfAbsent(claims.jti(), claims.userId(),
                    OffsetDateTime.ofInstant(claims.expiresAt(), zoneId), "LOGOUT");
        }
    }

    private LoginResult issuePair(UserAuthSnapshot user, String userAgent, String ip) {
        IssuedAccessToken access = tokenProvider.issue(user.id(), user.username(),
                user.systemAdmin(), user.tokenEpoch());
        RefreshTokenService.IssuedRefreshToken refresh =
                refreshTokenService.issueNewFamily(user.id(), userAgent, ip);
        TokenResponse body = new TokenResponse(access.token(), access.expiresIn(), toView(user));
        return new LoginResult(body, refresh.raw(), refreshTokenService.ttlSeconds());
    }

    private static AuthUserView toView(UserAuthSnapshot user) {
        return new AuthUserView(user.id(), user.username(), user.displayName(), user.email(),
                user.avatarUrl(), user.systemAdmin());
    }

    /**
     * 登录/刷新结果：响应体 + 需要写入 Cookie 的 refresh 明文。
     *
     * @param body          响应体
     * @param refreshToken  refresh 明文（写 Cookie，不进 body）；
     *                      {@code null} 表示宽限期内的并发刷新重放，不更新 Cookie
     * @param refreshMaxAge Cookie 存活秒数
     */
    public record LoginResult(TokenResponse body, String refreshToken, long refreshMaxAge) {
    }
}
