// SPDX-License-Identifier: MIT
package com.steadtrack.health.dto;

/**
 * 单个关键依赖的健康状态。
 *
 * @param status {@code UP} 或 {@code DOWN}
 */
public record DependencyStatus(String status) {
}
