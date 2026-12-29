// SPDX-License-Identifier: MIT
/**
 * 「重建统计」交互文案（P5 / 管理员手动重建）。
 *
 * 重建接口同步执行且可能耗时数分钟，`rebuildStats` 以 `silentError: true`
 * 交由调用方展示提示；这里集中放纯函数，便于单测覆盖错误分支。
 */
import { ApiError } from '@/api/types'
import { errorMessage } from '@/utils/error'

/** 后端持锁冲突：HTTP 409 + 业务码 5020。 */
export const STATS_REBUILD_RUNNING_CODE = 5020

/** 超过该耗时后在成功 Toast 中补充耗时，让管理员确认长任务已结束。 */
const REBUILD_SLOW_HINT_MS = 5_000

export interface StatsRebuildErrorNotice {
  level: 'warning' | 'error'
  message: string
}

/** axios 超时错误：XHR 默认 ECONNABORTED，开启 clarifyTimeoutError 时为 ETIMEDOUT。 */
function isTimeoutCause(cause: unknown): boolean {
  if (typeof cause !== 'object' || cause === null) {
    return false
  }
  const record = cause as { code?: unknown; message?: unknown }
  return (
    record.code === 'ETIMEDOUT' ||
    (typeof record.message === 'string' && record.message.toLowerCase().includes('timeout'))
  )
}

/** 错误 → 提示级别与文案；409/5020 与超时都不应显示「网络异常」。 */
export function statsRebuildErrorNotice(error: unknown): StatsRebuildErrorNotice {
  if (error instanceof ApiError) {
    if (error.code === STATS_REBUILD_RUNNING_CODE) {
      return { level: 'warning', message: '统计重建正在进行中，请稍后刷新查看' }
    }
    if (isTimeoutCause(error.cause)) {
      return {
        level: 'warning',
        message: '重建耗时较长，服务端可能仍在执行，请稍后刷新查看统计结果；请勿重复提交',
      }
    }
    const text = errorMessage(error.code, error.message || '统计重建失败')
    return {
      level: 'error',
      message: error.traceId ? `${text}（traceId：${error.traceId}）` : text,
    }
  }
  return { level: 'error', message: '统计重建失败，请检查网络连接后重试' }
}

/** 二次确认文案：说明范围、耗时预期与「勿重复提交」。 */
export function statsRebuildConfirmMessage(
  projectKey: string | null,
  projectCount: number,
): string {
  const suffix = '重建统计数据，项目较多时可能需要数分钟，期间请勿重复提交。确定继续？'
  if (projectKey) {
    return `将对项目 ${projectKey} ${suffix}`
  }
  if (projectCount > 0) {
    return `将对 ${projectCount} 个进行中项目${suffix}`
  }
  return `将对全部进行中项目${suffix}`
}

/** 成功 Toast：长耗时补一句「已完成 / 耗时」，短耗时保持原提示。 */
export function statsRebuildSuccessMessage(calcVersion: number, elapsedMs: number): string {
  if (elapsedMs >= REBUILD_SLOW_HINT_MS) {
    return `统计重建已完成（calc_version=${calcVersion}，耗时约 ${Math.round(elapsedMs / 1000)} 秒）`
  }
  return `统计已重建（calc_version=${calcVersion}）`
}
