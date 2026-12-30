// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.domain;

import lombok.Getter;
import lombok.Setter;

/**
 * 状态引用计数行（{@code group by state_id}，含软删）。
 */
@Getter
@Setter
public class StateItemCountRow {

    private Long stateId;

    private Long itemCount;
}