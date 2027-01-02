// SPDX-License-Identifier: MIT
package com.steadtrack.user.service;

import com.steadtrack.user.api.UserAuthSnapshot;
import com.steadtrack.user.api.UserCandidate;
import com.steadtrack.user.api.UserQueryPort;
import com.steadtrack.user.domain.AppUser;
import com.steadtrack.user.domain.UserStatus;
import com.steadtrack.user.repository.AppUserMapper;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;

/**
 * {@link UserQueryPort} 实现。
 */
@Service
public class UserQueryService implements UserQueryPort {

    private final AppUserMapper appUserMapper;

    public UserQueryService(AppUserMapper appUserMapper) {
        this.appUserMapper = appUserMapper;
    }

    @Override
    public UserAuthSnapshot findByUsername(String username) {
        if (username == null || username.isBlank()) {
            return null;
        }
        return toSnapshot(appUserMapper.findByUsernameLower(username.trim().toLowerCase(Locale.ROOT)));
    }

    @Override
    public UserAuthSnapshot findById(long userId) {
        return toSnapshot(appUserMapper.findByIdActive(userId));
    }

    @Override
    public List<UserCandidate> searchActive(String keyword, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        String normalized = keyword == null || keyword.isBlank() ? null : keyword.trim();
        // AppUserMapper.search 已按 deleted_at 过滤；此处再按 status = ACTIVE 收敛。
        return appUserMapper.search(normalized, UserStatus.ACTIVE.name()).stream()
                .filter(AppUser::isActive)
                .sorted(Comparator.comparingLong(AppUser::getId).reversed())
                .limit(limit)
                .map(user -> new UserCandidate(
                        user.getId(),
                        user.getUsername(),
                        user.getDisplayName(),
                        user.getAvatarUrl()))
                .toList();
    }

    private UserAuthSnapshot toSnapshot(AppUser user) {
        if (user == null) {
            return null;
        }
        return new UserAuthSnapshot(
                user.getId(),
                user.getUsername(),
                user.getPasswordHash(),
                user.getDisplayName(),
                user.getEmail(),
                user.getAvatarUrl(),
                user.isActive(),
                Boolean.TRUE.equals(user.getSystemAdmin()),
                user.epochOrZero());
    }
}
