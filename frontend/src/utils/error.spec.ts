// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { ERROR_CODE_MESSAGES, errorMessage } from './error'

describe('errorMessage', () => {
  const knownCases: Array<[number, string]> = [
    [2003, ERROR_CODE_MESSAGES[2003]],
    [2005, ERROR_CODE_MESSAGES[2005]],
    [4003, ERROR_CODE_MESSAGES[4003]],
    [2009, ERROR_CODE_MESSAGES[2009]],
  ]

  it.each(knownCases)('错误码 %i 使用登记的提示文案', (code, expected) => {
    expect(errorMessage(code, '服务端返回的兜底文案')).toBe(expected)
  })

  it('未登记的错误码回退到服务端 message', () => {
    expect(errorMessage(9999, '服务端返回的兜底文案')).toBe('服务端返回的兜底文案')
  })

  it('缺少错误码时回退到服务端 message', () => {
    expect(errorMessage(undefined, '网络异常')).toBe('网络异常')
  })
})
