// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { limitBatchKeys, summarizeBatchResult } from './batchResult'

describe('批量结果汇总', () => {
  it('统计成功 / 失败并补标题，失败行保留错误码', () => {
    const summary = summarizeBatchResult(
      {
        success: [
          { itemKey: 'PAY-1', version: '2' },
          { itemKey: 'PAY-2', version: '5' },
        ],
        failed: [{ itemKey: 'PAY-3', code: 4003, message: '版本冲突' }],
      },
      { 'PAY-1': '甲', 'PAY-2': '乙', 'PAY-3': '丙' },
    )

    expect(summary.successCount).toBe(2)
    expect(summary.failedCount).toBe(1)
    expect(summary.total).toBe(3)
    expect(summary.rows).toEqual([
      { itemKey: 'PAY-1', title: '甲', ok: true },
      { itemKey: 'PAY-2', title: '乙', ok: true },
      { itemKey: 'PAY-3', title: '丙', ok: false, code: 4003, message: '版本冲突' },
    ])
  })

  it('超出上限只取前 100 项并报告截断数量', () => {
    const keys = Array.from({ length: 150 }, (_, index) => `PAY-${index + 1}`)
    const limited = limitBatchKeys(keys)
    expect(limited.keys).toHaveLength(100)
    expect(limited.keys[0]).toBe('PAY-1')
    expect(limited.keys[99]).toBe('PAY-100')
    expect(limited.truncated).toBe(50)
  })

  it('未超出上限时截断数量为 0', () => {
    expect(limitBatchKeys(['PAY-1', 'PAY-2'])).toEqual({
      keys: ['PAY-1', 'PAY-2'],
      truncated: 0,
    })
  })
})