// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.auth.domain.RefreshRevokeReason;
import com.steadtrack.common.security.SessionInvalidationPort;
import org.springframework.stereotype.Service;

/**
 * {@link SessionInvalidationPort} 实现：把 common 的 {@link Reason} 映射到
 * {@code refresh_token.revoke_reason} 枚举后吊销。
 */
@Service
public class SessionInvalidationService implements SessionInvalidationPort {

    private final RefreshTokenService refreshTokenService;

    public SessionInvalidationService(RefreshTokenService refreshTokenService) {
        this.refreshTokenService = refreshTokenService;
    }

    @Override
    public void revokeAllOf(long userId, Reason reason) {
        RefreshRevokeReason mapped = switch (reason) {
            case ADMIN -> RefreshRevokeReason.ADMIN;
            case PASSWORD_CHANGED -> RefreshRevokeReason.PASSWORD_CHANGED;
        };
        refreshTokenService.revokeAllOfUser(userId, mapped);
    }
}
