// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api/types'
import {
  statsRebuildConfirmMessage,
  statsRebuildErrorNotice,
  statsRebuildSuccessMessage,
} from './statsRebuild'

describe('统计重建错误提示', () => {
  it('409 + 5020：提示重建进行中，不出现「网络异常」', () => {
    const notice = statsRebuildErrorNotice(
      new ApiError({ code: 5020, message: '统计重建任务正在运行', status: 409 }),
    )
    expect(notice).toEqual({
      level: 'warning',
      message: '统计重建正在进行中，请稍后刷新查看',
    })
    expect(notice.message).not.toContain('网络异常')
  })

  it('请求超时：提示服务端可能仍在执行且不要重复提交', () => {
    const notice = statsRebuildErrorNotice(
      new ApiError({
        code: -1,
        message: '网络异常，请检查连接',
        cause: { code: 'ECONNABORTED', message: 'timeout of 600000ms exceeded' },
      }),
    )
    expect(notice).toEqual({
      level: 'warning',
      message: '重建耗时较长，服务端可能仍在执行，请稍后刷新查看统计结果；请勿重复提交',
    })
  })

  it('clarifyTimeoutError 的 ETIMEDOUT 同样识别为超时', () => {
    const cause = Object.assign(new Error('timeout exceeded'), { code: 'ETIMEDOUT' })
    const notice = statsRebuildErrorNotice(
      new ApiError({ code: -1, message: '网络异常，请检查连接', cause }),
    )
    expect(notice.level).toBe('warning')
  })

  it('其它错误保留服务端文案并带 traceId', () => {
    const notice = statsRebuildErrorNotice(
      new ApiError({ code: 5000, message: '重建失败', traceId: 'trace-1', status: 500 }),
    )
    expect(notice).toEqual({ level: 'error', message: '重建失败（traceId：trace-1）' })
  })

  it('非 ApiError 回退到通用失败文案', () => {
    expect(statsRebuildErrorNotice(new Error('boom'))).toEqual({
      level: 'error',
      message: '统计重建失败，请检查网络连接后重试',
    })
  })
})

describe('统计重建确认文案', () => {
  it('全局范围展示项目数与耗时预期', () => {
    expect(statsRebuildConfirmMessage(null, 1361)).toBe(
      '将对 1361 个进行中项目重建统计数据，项目较多时可能需要数分钟，期间请勿重复提交。确定继续？',
    )
  })

  it('项目作用域使用项目 key', () => {
    expect(statsRebuildConfirmMessage('PAY', 1)).toBe(
      '将对项目 PAY 重建统计数据，项目较多时可能需要数分钟，期间请勿重复提交。确定继续？',
    )
  })
})

describe('统计重建成功文案', () => {
  it('耗时较短保持原提示', () => {
    expect(statsRebuildSuccessMessage(7, 1_200)).toBe('统计已重建（calc_version=7）')
  })

  it('耗时超过阈值提示已完成并带上耗时', () => {
    expect(statsRebuildSuccessMessage(7, 12_400)).toBe(
      '统计重建已完成（calc_version=7，耗时约 12 秒）',
    )
  })
})
