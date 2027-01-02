// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.common.security.RefreshTokenIssuancePort;
import org.springframework.stereotype.Service;

/**
 * {@link RefreshTokenIssuancePort} 实现：委托 {@link RefreshTokenService} 签发新令牌族。
 */
@Service
public class RefreshTokenIssuanceService implements RefreshTokenIssuancePort {

    private final RefreshTokenService refreshTokenService;

    public RefreshTokenIssuanceService(RefreshTokenService refreshTokenService) {
        this.refreshTokenService = refreshTokenService;
    }

    @Override
    public String issueNewFamily(long userId, String userAgent, String ip) {
        return refreshTokenService.issueNewFamily(userId, userAgent, ip).raw();
    }

    @Override
    public long ttlSeconds() {
        return refreshTokenService.ttlSeconds();
    }
}
