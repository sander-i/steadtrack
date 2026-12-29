// SPDX-License-Identifier: MIT
package com.steadtrack.ai.worker;

import com.steadtrack.ai.config.AiProperties;
import com.steadtrack.ai.service.AiRuntimeSettings;
import com.steadtrack.ai.service.AiScheduleService;
import com.steadtrack.ai.service.AiScheduleService.ScheduleWindowResult;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Cron 定时调度轮询器（STEADTRACK-34）。
 *
 * <p>维护本实例已处理窗口游标，每个 tick 只扫描上次游标之后到当前秒的区间；真正去重由
 * {@code ai_schedule_run(project_id, scheduled_slot)} 唯一约束保证，因此跨实例、重启或
 * 同秒重复调用不会重复触发。</p>
 */
@Component
public class AiCronScheduler {

    private static final Logger log = LoggerFactory.getLogger(AiCronScheduler.class);

    private final AiProperties properties;
    private final AiScheduleService scheduleService;
    private final AiRuntimeSettings runtimeSettings;

    /** 上次成功处理的窗口终点（秒级）；仅本实例内存状态，重启后由数据库唯一键兜底。 */
    private volatile Instant cursor;

    /** 上次定时入口执行时间；用于按可配置 scheduleTickMs 节流。 */
    private volatile Instant lastScheduledAt;

    /** 当前时间来源；测试可替换为固定时钟。 */
    Supplier<Instant> clock = Instant::now;

    public AiCronScheduler(AiProperties properties, AiScheduleService scheduleService,
            AiRuntimeSettings runtimeSettings) {
        this.properties = properties;
        this.scheduleService = scheduleService;
        this.runtimeSettings = runtimeSettings;
    }

    @Scheduled(fixedDelay = 500)
    public void tick() {
        try {
            Instant now = clock.get();
            long intervalMs = Math.max(1L, runtimeSettings.scheduleTickMs());
            Instant last = lastScheduledAt;
            if (last != null && !now.isBefore(last) && now.isBefore(last.plusMillis(intervalMs))) {
                return;
            }
            runTick();
            lastScheduledAt = now;
        } catch (Exception ex) {
            log.warn("ai cron scheduler tick failed: {}", ex.getClass().getSimpleName());
        }
    }

    /**
     * 执行一次窗口扫描；供测试或手工补偿调用。
     *
     * <p>首次启用从当前秒开始，不回溯历史；功能/调度开关关闭时清空游标。调度异常时不推进
     * 游标，下个 tick 重试同一窗口（槽位唯一键仍保证不重复）。</p>
     */
    public synchronized ScheduleWindowResult runTick() {
        if (!properties.isEnabled() || !runtimeSettings.scheduleEnabled()) {
            cursor = null;
            return ScheduleWindowResult.ZERO;
        }
        Instant now = clock.get().truncatedTo(ChronoUnit.SECONDS);
        Instant from;
        if (cursor == null) {
            from = now;
        } else if (cursor.isBefore(now)) {
            from = cursor.plusSeconds(1);
        } else {
            // 同秒重复 tick 或时钟回拨：不重复扫描已处理窗口，也不推进游标。
            if (now.isBefore(cursor)) {
                cursor = now;
            }
            return ScheduleWindowResult.ZERO;
        }
        ScheduleWindowResult result = scheduleService.runWindow(from, now);
        cursor = now;
        return result;
    }

    /** 当前游标（仅供诊断/测试）。 */
    public Instant cursor() {
        return cursor;
    }
}
