// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.steadtrack.common.mybatis.typehandler.StringArrayTypeHandler;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;

/**
 * Agent API 令牌（表 {@code api_token}，V11）。
 *
 * <p>只存 SHA-256 哈希；明文仅在创建响应中出现一次。</p>
 */
@Getter
@Setter
@TableName(value = "api_token", autoResultMap = true)
public class ApiToken {

    @TableId(value = "id", type = IdType.INPUT)
    private UUID id;

    private Long userId;

    private String name;

    private String tokenHash;

    private String tokenPrefix;

    @TableField(typeHandler = StringArrayTypeHandler.class)
    private String[] scopes;

    private OffsetDateTime expiresAt;

    private OffsetDateTime lastUsedAt;

    private OffsetDateTime revokedAt;

    private OffsetDateTime createdAt;
}
