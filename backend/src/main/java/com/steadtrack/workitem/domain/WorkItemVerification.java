// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * BUG 修复验收记录（表 {@code work_item_verification}，V12 / STEADTRACK-20）。
 *
 * <p>只追加：没有更新/删除接口，普通工作项编辑也无法修改。{@code enteredAt}
 * 是该次进入验收状态的时间，{@code durationSeconds} 在写入时求值一次。</p>
 */
@Getter
@Setter
@TableName("work_item_verification")
public class WorkItemVerification {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long itemId;

    private Long projectId;

    private Long verifierId;

    /** PASS / FAIL。 */
    private String conclusion;

    private String environment;

    /** 验证版本 / 构建号。 */
    private String verifiedVersion;

    private String note;

    private String evidenceUrl;

    /** 提交结论时所处的验收状态。 */
    private Long stateId;

    /** 进入验收状态的时间（取自最近 state_id 事件）。 */
    private OffsetDateTime enteredAt;

    private Long durationSeconds;

    private OffsetDateTime createdAt;
}
