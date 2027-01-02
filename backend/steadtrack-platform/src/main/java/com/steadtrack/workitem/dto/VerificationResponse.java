// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

import java.time.OffsetDateTime;

/**
 * 验证记录响应（STEADTRACK-20）。
 *
 * @param id           记录 ID（字符串）
 * @param verifierId   验证人 ID（字符串）
 * @param verifierName 验证人昵称
 * @param verifierAvatarUrl 验证人头像，可空
 * @param conclusion   PASS / FAIL
 * @param environment  验证环境
 * @param version      验证版本
 * @param note         验证备注 / 打回原因
 * @param evidenceUrl  证据链接
 * @param stateId     提交时所处的验收状态 ID（字符串）
 * @param enteredAt   进入验收状态时间
 * @param durationSeconds 验收时长（秒，JSON 数字）
 * @param createdAt   提交时间
 */
public record VerificationResponse(
        long id,
        long verifierId,
        String verifierName,
        String verifierAvatarUrl,
        String conclusion,
        String environment,
        String version,
        String note,
        String evidenceUrl,
        long stateId,
        OffsetDateTime enteredAt,
        long durationSeconds,
        OffsetDateTime createdAt) {
}
