// SPDX-License-Identifier: MIT
package com.steadtrack.auth.service;

import com.steadtrack.auth.repository.AccessTokenBlacklistMapper;
import com.steadtrack.common.security.TokenRevocationPort;
import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserQueryPort;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * {@link TokenRevocationPort} 实现：黑名单点查 + 令牌纪元。
 *
 * <p>刻意不做应用层缓存：缓存会把「立即失效」退化为「缓存期内仍有效」（D-06）。</p>
 */
@Service
public class AccessTokenRevocationService implements TokenRevocationPort {

    private final AccessTokenBlacklistMapper blacklistMapper;
    private final UserQueryPort userQueryPort;

    public AccessTokenRevocationService(AccessTokenBlacklistMapper blacklistMapper,
            UserQueryPort userQueryPort) {
        this.blacklistMapper = blacklistMapper;
        this.userQueryPort = userQueryPort;
    }

    @Override
    public boolean isRevoked(UUID jti) {
        return jti != null && blacklistMapper.existsByJti(jti);
    }

    @Override
    public int epochOf(long userId) {
        UserAuthSnapshot user = userQueryPort.findById(userId);
        return user == null ? -1 : user.tokenEpoch();
    }
}
