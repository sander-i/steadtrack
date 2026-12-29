// SPDX-License-Identifier: MIT
package com.steadtrack.apitoken.dto;

/**
 * 可勾选的权限项。
 *
 * @param code  权限码
 * @param label 展示名
 */
public record ApiTokenScopeView(String code, String label) {
}
