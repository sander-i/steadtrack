// SPDX-License-Identifier: MIT
package com.steadtrack.auth.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/**
 * 刷新令牌（表 {@code refresh_token}，V1）。
 *
 * <p>只存 SHA-256 哈希；明文仅在 httpOnly Cookie 中出现。</p>
 */
@Getter
@Setter
@TableName("refresh_token")
public class RefreshToken {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String tokenHash;

    private UUID familyId;

    private OffsetDateTime issuedAt;

    private OffsetDateTime expiresAt;

    private OffsetDateTime revokedAt;

    private Long replacedBy;

    private String revokeReason;

    private String userAgent;

    /** PostgreSQL {@code inet}，按字符串写入。 */
    private String ip;

    public boolean isUsable() {
        return revokedAt == null && expiresAt != null && expiresAt.isAfter(OffsetDateTime.now());
    }
}
