// SPDX-License-Identifier: MIT
package com.steadtrack.user.service;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.api.PageResult;
import com.steadtrack.common.security.SessionInvalidationPort;
import com.steadtrack.common.web.BusinessException;
import com.steadtrack.common.web.NotFoundException;
import com.steadtrack.user.domain.AppUser;
import com.steadtrack.user.domain.UserStatus;
import com.steadtrack.user.dto.UserCreateRequest;
import com.steadtrack.user.dto.UserResponse;
import com.steadtrack.user.dto.UserUpdateRequest;
import com.steadtrack.user.repository.AppUserMapper;
import java.util.List;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户管理（管理员，FR-USER-01）。
 *
 * <p>停用 / 改密会递增 {@code token_epoch} 并吊销全部 refresh，使该用户所有会话立即失效。</p>
 */
@Service
public class UserService {

    private final AppUserMapper appUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionInvalidationPort sessionInvalidationPort;

    public UserService(AppUserMapper appUserMapper, PasswordEncoder passwordEncoder,
            SessionInvalidationPort sessionInvalidationPort) {
        this.appUserMapper = appUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.sessionInvalidationPort = sessionInvalidationPort;
    }

    /**
     * 管理员列表（关键字 + 状态过滤，分页在应用层切片）。
     */
    public PageResult<UserResponse> list(String keyword, String status, int page, int size) {
        List<AppUser> rows = appUserMapper.search(blankToNull(keyword), blankToNull(status));
        long total = rows.size();
        int from = Math.min((page - 1) * size, rows.size());
        int to = Math.min(from + size, rows.size());
        List<UserResponse> list = rows.subList(from, to).stream().map(UserService::toResponse).toList();
        return new PageResult<>(list, total, page, size);
    }

    /**
     * 创建用户。
     */
    @Transactional
    public UserResponse create(UserCreateRequest request) {
        String lower = request.username().trim().toLowerCase(Locale.ROOT);
        if (appUserMapper.findByUsernameLower(lower) != null) {
            throw new BusinessException(ErrorCode.USERNAME_EXISTS);
        }
        AppUser user = new AppUser();
        user.setUsername(request.username().trim());
        user.setUsernameLower(lower);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setDisplayName(request.displayName().trim());
        user.setEmail(blankToNull(request.email()));
        user.setStatus(UserStatus.ACTIVE.name());
        user.setSystemAdmin(Boolean.TRUE.equals(request.systemAdmin()));
        user.setTokenEpoch(0);
        try {
            appUserMapper.insert(user);
        } catch (DuplicateKeyException ex) {
            // 并发创建同名或同邮箱：唯一索引兜底
            throw new BusinessException(ErrorCode.USERNAME_EXISTS);
        }
        return toResponse(appUserMapper.findByIdActive(user.getId()));
    }

    /**
     * 更新用户（停用 / 启用 / 重置密码 / 系统管理员标记）。
     *
     * @param actorId 当前操作人，用于「不能停用自己」
     */
    @Transactional
    public UserResponse update(long userId, UserUpdateRequest request, long actorId) {
        AppUser user = requireUser(userId);

        boolean statusChangedToDisabled = false;
        if (request.status() != null) {
            String next = request.status().trim().toUpperCase(Locale.ROOT);
            if (!UserStatus.ACTIVE.name().equals(next) && !UserStatus.DISABLED.name().equals(next)) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "status 只允许 ACTIVE 或 DISABLED");
            }
            if (UserStatus.DISABLED.name().equals(next)
                    && !UserStatus.DISABLED.name().equals(user.getStatus())) {
                if (userId == actorId) {
                    throw new BusinessException(ErrorCode.CANNOT_DISABLE_SELF);
                }
                if (Boolean.TRUE.equals(user.getSystemAdmin())) {
                    long admins = appUserMapper.countActiveSystemAdmins();
                    if (admins <= 1) {
                        throw new BusinessException(ErrorCode.LAST_ADMIN_PROTECTED);
                    }
                }
                statusChangedToDisabled = true;
            }
            user.setStatus(next);
        }

        boolean passwordReset = false;
        if (request.password() != null && !request.password().isBlank()) {
            user.setPasswordHash(passwordEncoder.encode(request.password()));
            passwordReset = true;
        }

        if (request.systemAdmin() != null) {
            if (Boolean.FALSE.equals(request.systemAdmin())
                    && Boolean.TRUE.equals(user.getSystemAdmin())) {
                long admins = appUserMapper.countActiveSystemAdmins();
                if (admins <= 1) {
                    throw new BusinessException(ErrorCode.LAST_ADMIN_PROTECTED);
                }
            }
            user.setSystemAdmin(request.systemAdmin());
        }

        if (request.displayName() != null) {
            user.setDisplayName(request.displayName().trim());
        }
        if (request.email() != null) {
            user.setEmail(blankToNull(request.email()));
        }

        try {
            appUserMapper.updateById(user);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.USERNAME_EXISTS, "邮箱已被占用");
        }

        if (statusChangedToDisabled || passwordReset) {
            // 全设备下线：递增 epoch + 吊销全部 refresh
            appUserMapper.bumpTokenEpoch(userId);
            sessionInvalidationPort.revokeAllOf(userId, statusChangedToDisabled
                    ? SessionInvalidationPort.Reason.ADMIN
                    : SessionInvalidationPort.Reason.PASSWORD_CHANGED);
        }
        return toResponse(requireUser(userId));
    }

    private AppUser requireUser(long userId) {
        AppUser user = appUserMapper.findByIdActive(userId);
        if (user == null) {
            throw new NotFoundException(ErrorCode.USER_NOT_FOUND, ErrorCode.USER_NOT_FOUND.message());
        }
        return user;
    }

    static UserResponse toResponse(AppUser user) {
        return new UserResponse(
                user.getId(),
                user.getUsername(),
                user.getDisplayName(),
                user.getEmail(),
                user.getAvatarUrl(),
                user.getStatus(),
                Boolean.TRUE.equals(user.getSystemAdmin()),
                user.getLastLoginAt(),
                user.getCreatedAt());
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
