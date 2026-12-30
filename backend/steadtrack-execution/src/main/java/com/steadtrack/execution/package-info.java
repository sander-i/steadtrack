/**
 * SteadTrack 外部长耗时/流式集成任务异步执行层（Phase 0 骨架）。
 *
 * <p>承载跨厂商控制面异步任务状态机、混合回调/轮询追踪与流式增量日志分块推送；
 * 领域编排队列（{@code ai_job} 与 {@code joint_iteration_run}）继续保留在各自业务模块。</p>
 */
package com.steadtrack.execution;
