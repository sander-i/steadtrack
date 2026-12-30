// SPDX-License-Identifier: MIT
package com.steadtrack.common.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 启用定时任务（P1 起：认证数据清理；P5 起：统计重建）。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
