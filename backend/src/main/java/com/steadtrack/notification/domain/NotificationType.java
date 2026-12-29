// SPDX-License-Identifier: MIT
package com.steadtrack.notification.domain;

import com.steadtrack.common.api.ErrorCode;
import com.steadtrack.common.web.BadRequestException;
import java.util.Locale;
import java.util.Set;

/**
 * 通知类型（设计 §3.1 / Q-01）：固定 6 类，与数据库 CHECK 一致。
 *
 * <p>{@code MENTIONED} 与 {@code COMMENTED} 互斥：一条评论既 @ 我又只是评论时，
 * 只生成 {@code MENTIONED}（@ 是更明确的呼叫）。{@code VERIFICATION} 为 STEADTRACK-20
 * 新增：BUG 验收结论通知修复人。</p>
 */
public enum NotificationType {

    ASSIGNED,
    STATE_CHANGED,
    COMMENTED,
    MENTIONED,
    RESTORED,
    VERIFICATION,
    /** STEADTRACK-31：AI 自动化配置/任务状态通知。 */
    AI_AUTOMATION;

    /** 可被用户偏好关闭的类型集合；{@code MENTIONED} 恒开，不在此列。 */
    private static final Set<NotificationType> PREFERENCE_CONTROLLED =
            Set.of(ASSIGNED, STATE_CHANGED, COMMENTED, RESTORED, VERIFICATION, AI_AUTOMATION);

    /**
     * 该类型是否受通知偏好控制。{@code MENTIONED} 恒为 true（产品决策 §4.7）。
     */
    public boolean isPreferenceControlled() {
        return PREFERENCE_CONTROLLED.contains(this);
    }

    /**
     * 解析查询参数中的类型；非法值抛 6003。
     */
    public static NotificationType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(ErrorCode.NOTIFICATION_TYPE_INVALID,
                    ErrorCode.NOTIFICATION_TYPE_INVALID.message());
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException(ErrorCode.NOTIFICATION_TYPE_INVALID,
                    ErrorCode.NOTIFICATION_TYPE_INVALID.message());
        }
    }
}
