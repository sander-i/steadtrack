// SPDX-License-Identifier: MIT
package com.steadtrack.user.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.security.IssuedAccessToken;
import com.steadtrack.common.security.JwtTokenProvider;
import com.steadtrack.common.security.RefreshTokenIssuancePort;
import com.steadtrack.common.security.SessionInvalidationPort;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.user.domain.AppUser;
import com.steadtrack.user.dto.PasswordChangeRequest;
import com.steadtrack.user.dto.PasswordChangeResponse;
import com.steadtrack.user.dto.ProfileUpdateRequest;
import com.steadtrack.user.dto.UserResponse;
import com.steadtrack.user.repository.AppUserMapper;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 个人资料读写（FR-USER-02，{@code /me}）。
 */
@Service
public class ProfileService {

    private final AppUserMapper appUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionInvalidationPort sessionInvalidationPort;
    private final RefreshTokenIssuancePort refreshTokenIssuancePort;
    private final JwtTokenProvider tokenProvider;

    public ProfileService(AppUserMapper appUserMapper, PasswordEncoder passwordEncoder,
            SessionInvalidationPort sessionInvalidationPort,
            RefreshTokenIssuancePort refreshTokenIssuancePort, JwtTokenProvider tokenProvider) {
        this.appUserMapper = appUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.sessionInvalidationPort = sessionInvalidationPort;
        this.refreshTokenIssuancePort = refreshTokenIssuancePort;
        this.tokenProvider = tokenProvider;
    }

    public UserResponse current(long userId) {
        return UserService.toResponse(require(userId));
    }

    @Transactional
    public UserResponse update(long userId, ProfileUpdateRequest request) {
        AppUser user = require(userId);
        // 未传的字段保持原值；显式传空串表示清空（null 写库）。
        String displayName = user.getDisplayName();
        if (request.displayName() != null) {
            displayName = request.displayName().trim();
            if (displayName.isEmpty()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "昵称不能为空");
            }
        }
        String avatarUrl = user.getAvatarUrl();
        if (request.avatarUrl() != null) {
            avatarUrl = request.avatarUrl().isBlank() ? null : request.avatarUrl().trim();
        }
        String email = user.getEmail();
        if (request.email() != null) {
            email = request.email().isBlank()
                    ? null
                    : request.email().trim().toLowerCase(Locale.ROOT);
        }
        try {
            // 用显式 UPDATE 而非 updateById：MyBatis-Plus 默认跳过 null 字段，
            // 会导致「清空头像 / 清空邮箱」失效（FR-USER-02）。
            appUserMapper.updateProfile(userId, displayName, avatarUrl, email);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "邮箱已被占用");
        }
        return UserService.toResponse(require(userId));
    }

    /**
     * 自助修改密码。
     *
     * <p>成功后递增 {@code token_epoch} 并吊销全部 refresh：其它设备的 access 立即失效、
     * 无法续期。当前设备重新签发 access + refresh，避免改完密码就被登出。</p>
     *
     * @param userAgent 当前设备 UA（写入新 refresh 令牌的审计字段）
     * @param ip        当前设备 IP
     */
    @Transactional
    public PasswordChangeResult changePassword(long userId, PasswordChangeRequest request,
            String userAgent, String ip) {
        AppUser user = require(userId);
        if (!passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
            // 当前密码错误：401 + 2001，不区分其它信息
            throw new BusinessException(ErrorCode.BAD_CREDENTIALS, "当前密码错误");
        }
        if (passwordEncoder.matches(request.newPassword(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "新密码不能与当前密码相同");
        }

        appUserMapper.updatePasswordHash(userId, passwordEncoder.encode(request.newPassword()));
        appUserMapper.bumpTokenEpoch(userId);
        // 全设备下线：旧 access 因 epoch 失效，refresh 全部吊销
        sessionInvalidationPort.revokeAllOf(userId,
                SessionInvalidationPort.Reason.PASSWORD_CHANGED);
        // 保留当前设备：重新签发 refresh（旧 Cookie 已被上面的吊销覆盖）
        String refreshToken = refreshTokenIssuancePort.issueNewFamily(userId, userAgent, ip);
        long refreshMaxAge = refreshTokenIssuancePort.ttlSeconds();

        Integer epoch = appUserMapper.findTokenEpoch(userId);
        IssuedAccessToken access = tokenProvider.issue(userId, user.getUsername(),
                Boolean.TRUE.equals(user.getSystemAdmin()), epoch == null ? 0 : epoch);
        return new PasswordChangeResult(
                new PasswordChangeResponse(access.token(), access.expiresIn()),
                refreshToken, refreshMaxAge);
    }

    private AppUser require(long userId) {
        AppUser user = appUserMapper.findByIdActive(userId);
        if (user == null) {
            throw new NotFoundException(ErrorCode.USER_NOT_FOUND, ErrorCode.USER_NOT_FOUND.message());
        }
        return user;
    }

    /**
     * 改密结果：响应体 + 当前设备的新 refresh 明文（只用于写 httpOnly Cookie）。
     *
     * @param body          响应体
     * @param refreshToken  refresh 明文
     * @param refreshMaxAge Cookie 存活秒数
     */
    public record PasswordChangeResult(PasswordChangeResponse body, String refreshToken,
            long refreshMaxAge) {
    }
}
