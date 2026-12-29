// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { isValidProjectKey, normalizeProjectKey } from './projectValidation'

describe('isValidProjectKey', () => {
  it.each(['AB', 'PAY', 'CRM', 'ABCDEFGHIJ'])('接受合法 key：%s', (key) => {
    expect(isValidProjectKey(key)).toBe(true)
  })
  it.each(['A', 'ABCDEFGHIJK', 'pay', 'P1Y', 'PAY-1', '', ' PAY', 'PAY '])(
    '拒绝非法 key：%j',
    (key) => {
      expect(isValidProjectKey(key)).toBe(false)
    },
  )
})

describe('normalizeProjectKey', () => {
  it('转大写并去掉非字母字符', () => {
    expect(normalizeProjectKey('p1a2y3')).toBe('PAY')
    expect(normalizeProjectKey(' pay ')).toBe('PAY')
  })

  it('截断到 10 位', () => {
    expect(normalizeProjectKey('abcdefghijkl')).toBe('ABCDEFGHIJ')
  })

  it('清洗后的值仍满足 key 校验', () => {
    expect(isValidProjectKey(normalizeProjectKey('pay'))).toBe(true)
  })

  it('全非法字符得到空串', () => {
    expect(normalizeProjectKey('123-')).toBe('')
  })
})
