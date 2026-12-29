// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 父链节点（STEADTRACK-18）：列表/看板/详情展示「根 → 直接父」的面包屑。
 *
 * @param itemKey 工作项编号
 * @param title   标题
 * @param type    类型（REQUIREMENT / TASK / BUG）
 */
public record ParentChainNode(String itemKey, String title, String type) {
}
