// SPDX-License-Identifier: MIT
package com.steadtrack.auth.domain;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 登录失败计数（表 {@code login_attempt}，V1）。
 *
 * <p>以 {@code username_lower} 为主键，一次原子 upsert 完成「累加 + 判定锁定 + 清零」。</p>
 */
@Getter
@Setter
@TableName("login_attempt")
public class LoginAttempt {

    @TableId("username_lower")
    private String usernameLower;

    private Short failCount;

    private OffsetDateTime lockedUntil;

    private OffsetDateTime lastFailedAt;

    private String lastIp;
}
