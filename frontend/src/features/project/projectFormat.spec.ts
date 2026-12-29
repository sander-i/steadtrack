// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { projectKeyGradient } from './projectFormat'

describe('projectKeyGradient', () => {
  it('按项目 key 稳定映射双色渐变且忽略大小写与空白', () => {
    const a = projectKeyGradient('STEADTRACK')
    const b = projectKeyGradient(' steadtrack ')
    expect(a).toContain('linear-gradient')
    expect(a).toBe(b)
  })

  it('空值回退默认渐变', () => {
    expect(projectKeyGradient('')).toContain('linear-gradient')
    expect(projectKeyGradient(null)).toContain('linear-gradient')
  })
})
