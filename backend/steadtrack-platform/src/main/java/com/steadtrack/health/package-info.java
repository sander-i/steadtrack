// SPDX-License-Identifier: MIT
/**
 * 服务健康查询模块：{@code GET /api/v1/steadtrack/health}。
 *
 * <p>匿名只读接口，供探活、监控与负载均衡使用；按客户端 IP 固定窗口限流。</p>
 *
 * <p>允许依赖：{@code com.steadtrack.common}。<br>
 * 禁止依赖：其余业务模块。</p>
 */
package com.steadtrack.health;
