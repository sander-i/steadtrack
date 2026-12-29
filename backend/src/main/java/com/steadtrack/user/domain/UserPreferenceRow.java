// SPDX-License-Identifier: MIT
package com.steadtrack.user.domain;

import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * {@code user_preference} 行（jsonb 列以 text 读取，由服务层用 Jackson 解析）。
 */
@Getter
@Setter
public class UserPreferenceRow {

    private Long userId;

    private String listColumns;

    private String boardSettings;

    /** 扩展位 JSON 对象（M3 起存通知偏好）；同样以 text 读取。 */
    private String extra;

    private OffsetDateTime updatedAt;
}