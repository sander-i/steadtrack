// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock, errorMock } = vi.hoisted(() => ({
  requestMock: vi.fn(),
  errorMock: vi.fn(),
}))

vi.mock('@/api/client', () => ({
  default: { request: requestMock },
  request: vi.fn(),
}))

vi.mock('element-plus', () => ({
  ElMessage: { error: errorMock, success: vi.fn() },
}))

import { ApiError } from './types'
import {
  buildStatsExportParams,
  defaultExportFilename,
  downloadCsv,
  exportErrorMessage,
  isJsonBlob,
  parseContentDisposition,
  parseJsonBlobError,
  resolveFilename,
} from './download'

beforeEach(() => {
  requestMock.mockReset()
  errorMock.mockReset()
})

describe('Content-Disposition 解析', () => {
  it('解析带引号的 filename', () => {
    expect(
      parseContentDisposition('attachment; filename="steadtrack-monthly-PAY-20261207.csv"'),
    ).toEqual({
      filename: 'steadtrack-monthly-PAY-20261207.csv',
      filenameStar: null,
    })
  })

  it('解析 filename* 并按 UTF-8 解码', () => {
    expect(
      parseContentDisposition("attachment; filename*=UTF-8''steadtrack-%E6%9C%88%E6%8A%A5.csv"),
    ).toEqual({
      filename: null,
      filenameStar: 'steadtrack-月报.csv',
    })
  })

  it('同时存在时优先 filename*', () => {
    const header =
      "attachment; filename=\"fallback.csv\"; filename*=UTF-8''%E6%9C%88%E6%8A%A5.csv"
    expect(resolveFilename(header, 'default.csv')).toBe('月报.csv')
  })

  it('缺失 / 空 header 时回落默认名', () => {
    expect(parseContentDisposition(null)).toEqual({ filename: null, filenameStar: null })
    expect(parseContentDisposition(undefined)).toEqual({ filename: null, filenameStar: null })
    expect(parseContentDisposition('attachment')).toEqual({ filename: null, filenameStar: null })
    expect(resolveFilename(null, 'default.csv')).toBe('default.csv')
  })

  it('保留引号内空格，去掉参数两侧空白', () => {
    expect(parseContentDisposition('attachment; filename = "my report.csv"').filename).toBe(
      'my report.csv',
    )
    expect(parseContentDisposition('attachment; filename=  report.csv  ').filename).toBe(
      'report.csv',
    )
  })

  it('解析无引号 filename', () => {
    expect(
      parseContentDisposition('attachment; filename=steadtrack-annual-ALL-20261207.csv').filename,
    ).toBe('steadtrack-annual-ALL-20261207.csv')
  })

  it('文件名去掉路径与非法字符', () => {
    expect(resolveFilename('attachment; filename="../../evil.csv"', 'default.csv')).toBe(
      'evil.csv',
    )
    expect(resolveFilename('attachment; filename="a\u0000b.csv"', 'default.csv')).toBe('ab.csv')
  })
})

describe('isJsonBlob / 错误解析', () => {
  it('识别 JSON Blob，排除 CSV 与普通对象', () => {
    expect(isJsonBlob(new Blob(['{}'], { type: 'application/json;charset=UTF-8' }))).toBe(true)
    expect(isJsonBlob(new Blob(['{}'], { type: 'application/problem+json' }))).toBe(true)
    expect(isJsonBlob(new Blob(['a,b'], { type: 'text/csv;charset=UTF-8' }))).toBe(false)
    expect(isJsonBlob(new Blob(['{}'], { type: '' }))).toBe(false)
    expect(isJsonBlob({ type: 'application/json' })).toBe(false)
    expect(isJsonBlob(null)).toBe(false)
  })

  it('解析统一信封；非 JSON / 结构不符返回 null', async () => {
    const envelope = new Blob(
      [JSON.stringify({ code: 5010, message: '导出数据量为 0', data: null, traceId: 't-1' })],
      { type: 'application/json' },
    )
    await expect(parseJsonBlobError(envelope)).resolves.toEqual({
      code: 5010,
      message: '导出数据量为 0',
      traceId: 't-1',
    })

    await expect(
      parseJsonBlobError(new Blob(['a,b'], { type: 'text/csv' })),
    ).resolves.toBeNull()
    await expect(
      parseJsonBlobError(new Blob(['{"foo":1}'], { type: 'application/json' })),
    ).resolves.toBeNull()
  })

  it.each([
    [5010, '当前筛选无数据，无法导出'],
    [5011, '导出数据超过 10 万行上限，请缩小范围后重试'],
    [5012, '导出类型不支持，请刷新页面后重试'],
    [5003, '请先指定项目后再导出'],
  ])('错误码 %i 有明确文案', (code, expected) => {
    expect(exportErrorMessage(code, '服务端原文')).toBe(expected)
  })

  it('未登记错误码回退服务端 message', () => {
    expect(exportErrorMessage(9999, '服务端原文')).toBe('服务端原文')
    expect(exportErrorMessage(3010, '服务端原文')).toBe('你不是该项目的成员，无法导出')
    expect(exportErrorMessage(undefined, '服务端原文')).toBe('服务端原文')
  })
})

describe('导出 URL 参数构造', () => {
  it('月报：年份 + 项目', () => {
    expect(
      buildStatsExportParams({ type: 'monthly', year: 2026, projectKey: 'PAY' }),
    ).toEqual({
      type: 'monthly',
      project: 'PAY',
      year: 2026,
    })
  })

  it('月报 / 年报：全局页不发送 project', () => {
    expect(buildStatsExportParams({ type: 'monthly', year: 2026, projectKey: null })).toEqual({
      type: 'monthly',
      year: 2026,
    })
    expect(buildStatsExportParams({ type: 'annual', year: 2025 })).toEqual({
      type: 'annual',
      year: 2025,
    })
    expect(buildStatsExportParams({ type: 'annual', year: 2025, projectKey: 'PAY' })).toEqual({
      type: 'annual',
      project: 'PAY',
      year: 2025,
    })
  })

  it('items：带项目、筛选与排序，不带 page / size', () => {
    expect(
      buildStatsExportParams({
        type: 'items',
        projectKey: 'PAY',
        filter: {
          type: ['BUG', 'TASK'],
          state: ['s1'],
          assignee: ['u1', 'none'],
          module: ['payment'],
          priority: ['P1'],
          label: ['infra'],
          q: '回调',
          createdFrom: '2026-01-01',
          createdTo: '2026-12-31',
          dueFrom: '2026-02-01',
          dueTo: '2026-02-28',
          overdue: true,
          sort: 'priority,asc',
          page: 2,
          size: 50,
        },
      }),
    ).toEqual({
      type: 'items',
      project: 'PAY',
      itemType: ['BUG', 'TASK'],
      state: ['s1'],
      assignee: ['u1', 'none'],
      module: ['payment'],
      priority: ['P1'],
      label: ['infra'],
      q: '回调',
      createdFrom: '2026-01-01',
      createdTo: '2026-12-31',
      dueFrom: '2026-02-01',
      dueTo: '2026-02-28',
      overdue: true,
      sort: 'priority,asc',
    })
  })

  it('items：筛选为空时只带导出类型与项目（导出全部）', () => {
    expect(buildStatsExportParams({ type: 'items', projectKey: 'PAY', filter: {} })).toEqual({
      type: 'items',
      project: 'PAY',
    })
  })
})

describe('默认文件名', () => {
  it('按 type / KEY|ALL / 上海日期生成', () => {
    // UTC 15:30 = 上海 23:30，仍属同一天。
    const now = new Date('2026-12-07T15:30:00Z')
    expect(defaultExportFilename('annual', 'PAY', now)).toBe(
      'steadtrack-annual-PAY-20261207.csv',
    )
    expect(defaultExportFilename('monthly', null, now)).toBe(
      'steadtrack-monthly-ALL-20261207.csv',
    )
    expect(defaultExportFilename('items', 'pay', now)).toBe('steadtrack-items-pay-20261207.csv')
  })
})

describe('downloadCsv', () => {
  it('请求携带 blob / rawResponse / silentError 标记', async () => {
    requestMock.mockRejectedValueOnce(new ApiError({ code: 5011, message: '超限', status: 400 }))
    await expect(downloadCsv('/stats/export', { type: 'monthly', year: 2026 })).rejects.toBeInstanceOf(
      ApiError,
    )
    expect(requestMock).toHaveBeenCalledWith({
      url: '/stats/export',
      method: 'GET',
      params: { type: 'monthly', year: 2026 },
      responseType: 'blob',
      timeout: 120_000,
      rawResponse: true,
      silentError: true,
    })
  })

  it('JSON Blob 错误信封按 code 提示并 reject', async () => {
    const blob = new Blob(
      [JSON.stringify({ code: 5010, message: '导出数据量为 0', data: null, traceId: 'trace-9' })],
      { type: 'application/json;charset=UTF-8' },
    )
    requestMock.mockResolvedValueOnce({ data: blob, status: 400, headers: {} })

    await expect(downloadCsv('/stats/export', { type: 'items', project: 'PAY' })).rejects.toMatchObject(
      { code: 5010 },
    )
    expect(errorMock).toHaveBeenCalledWith('当前筛选无数据，无法导出')
  })

  it('ApiError 5011 展示上限文案', async () => {
    requestMock.mockRejectedValueOnce(new ApiError({ code: 5011, message: '超过 10 万行', status: 400 }))
    await expect(downloadCsv('/stats/export', { type: 'items' })).rejects.toBeInstanceOf(ApiError)
    expect(errorMock).toHaveBeenCalledWith('导出数据超过 10 万行上限，请缩小范围后重试')
  })

  it('401 展示登录失效文案（拦截器对 silentError 不弹提示）', async () => {
    requestMock.mockRejectedValueOnce(new ApiError({ code: 2005, message: '已过期', status: 401 }))
    await expect(downloadCsv('/stats/export', { type: 'items' })).rejects.toBeInstanceOf(ApiError)
    expect(errorMock).toHaveBeenCalledWith('登录状态已失效，请重新登录')
  })

  it('成功时按 Content-Disposition 触发 <a download>', async () => {
    const blob = new Blob(['﻿# 口径\n'], { type: 'text/csv;charset=UTF-8' })
    requestMock.mockResolvedValueOnce({
      data: blob,
      status: 200,
      headers: {
        'content-type': 'text/csv; charset=UTF-8',
        'content-disposition':
          "attachment; filename=\"fallback.csv\"; filename*=UTF-8''steadtrack-items-PAY-20261207.csv",
      },
    })

    const anchor = {
      href: '',
      download: '',
      rel: '',
      style: {} as CSSStyleDeclaration,
      click: vi.fn(),
      remove: vi.fn(),
    }
    vi.spyOn(document, 'createElement').mockReturnValue(anchor as unknown as HTMLElement)
    vi.spyOn(document.body, 'appendChild').mockReturnValue(anchor as unknown as Node)
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      value: vi.fn(() => 'blob:mock'),
    })
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      value: vi.fn(),
    })

    await downloadCsv('/stats/export', { type: 'items', project: 'PAY' })

    expect(anchor.download).toBe('steadtrack-items-PAY-20261207.csv')
    expect(anchor.click).toHaveBeenCalledTimes(1)
    expect(anchor.remove).toHaveBeenCalledTimes(1)
    expect(errorMock).not.toHaveBeenCalled()
  })
})