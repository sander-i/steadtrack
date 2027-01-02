// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 验证记录列表行：验证记录 + 验证人展示字段（一次 JOIN 带出，避免 N+1）。
 */
@Getter
@Setter
public class WorkItemVerificationViewRow {

    private Long id;

    private Long itemId;

    private Long verifierId;

    private String verifierName;

    private String verifierAvatarUrl;

    private String conclusion;

    private String environment;

    private String verifiedVersion;

    private String note;

    private String evidenceUrl;

    private Long stateId;

    private OffsetDateTime enteredAt;

    private Long durationSeconds;

    private OffsetDateTime createdAt;
}
