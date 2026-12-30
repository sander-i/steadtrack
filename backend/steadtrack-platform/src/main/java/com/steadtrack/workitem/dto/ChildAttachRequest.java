// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 挂载子项请求（FR-ITEM-05）。
 *
 * @param childKey 子项编号（必须与父项同项目、未删除）
 */
public record ChildAttachRequest(String childKey) {
}