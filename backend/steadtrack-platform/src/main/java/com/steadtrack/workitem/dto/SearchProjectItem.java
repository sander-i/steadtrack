// SPDX-License-Identifier: MIT
package com.steadtrack.workitem.dto;

/**
 * 全局搜索结果中的项目条目（命令面板用）。
 */
public record SearchProjectItem(String key, String name, String status) {
}
