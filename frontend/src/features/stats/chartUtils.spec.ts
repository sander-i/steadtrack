// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  areaPolygon,
  barGeometry,
  formatAxisTick,
  linePoints,
  niceTicks,
  pointsAttr,
  roundedTopBarPath,
  sparklinePoints,
  stackedBars,
} from './chartUtils'

describe('chartUtils.niceTicks', () => {
  it('按 1/2/2.5/5/10 步长生成覆盖最大值的刻度', () => {
    expect(niceTicks(182)).toEqual([0, 50, 100, 150, 200])
    expect(niceTicks(3)).toEqual([0, 1, 2, 3])
    expect(niceTicks(400)).toEqual([0, 100, 200, 300, 400])
  })

  it('最大值为 0 或非法时退化为整数刻度', () => {
    expect(niceTicks(0)).toEqual([0, 1, 2, 3, 4])
    expect(niceTicks(Number.NaN)).toEqual([0, 1, 2, 3, 4])
  })

  it('刻度严格升序且从 0 开始', () => {
    const ticks = niceTicks(97)
    expect(ticks[0]).toBe(0)
    for (let index = 1; index < ticks.length; index += 1) {
      expect(ticks[index]!).toBeGreaterThan(ticks[index - 1]!)
    }
  })
})

describe('chartUtils.barGeometry / stackedBars', () => {
  it('单柱按比例映射高度，y 为柱顶', () => {
    const bar = barGeometry(50, 200, {
      x: 10,
      width: 20,
      baselineY: 100,
      plotHeight: 80,
    })
    expect(bar).toEqual({ x: 10, y: 80, width: 20, height: 20 })
  })

  it('堆叠柱从底到顶累计偏移，总高度等于总值的比例', () => {
    const segments = stackedBars([10, 20, 30], 60, {
      x: 5,
      width: 16,
      baselineY: 100,
      plotHeight: 60,
    })
    expect(segments.map((segment) => segment.height)).toEqual([10, 20, 30])
    expect(segments.map((segment) => segment.offset)).toEqual([0, 10, 30])
    expect(segments.map((segment) => segment.y)).toEqual([90, 70, 40])
    const totalHeight = segments.reduce((sum, segment) => sum + segment.height, 0)
    expect(totalHeight).toBe(60)
  })

  it('gap 只作用于非顶层段', () => {
    const segments = stackedBars([10, 20, 30], 60, {
      x: 0,
      width: 10,
      baselineY: 100,
      plotHeight: 60,
      gap: 1,
    })
    expect(segments.map((segment) => segment.height)).toEqual([9, 19, 30])
    expect(segments[2]!.offset).toBe(30)
  })

  it('负值与非法值按 0 处理', () => {
    const bar = barGeometry(-5, 100, { x: 0, width: 10, baselineY: 50, plotHeight: 40 })
    expect(bar.height).toBe(0)
    expect(bar.y).toBe(50)
  })
})

describe('chartUtils.linePoints', () => {
  it('首尾对齐 xStart/xEnd，按 maxValue 映射 y', () => {
    const points = linePoints([0, 50, 100], {
      maxValue: 100,
      xStart: 0,
      xEnd: 100,
      baselineY: 100,
      plotHeight: 50,
    })
    expect(points).toEqual([
      { x: 0, y: 100 },
      { x: 50, y: 75 },
      { x: 100, y: 50 },
    ])
    expect(pointsAttr(points)).toBe('0,100 50,75 100,50')
  })

  it('单点居中，空数组返回空', () => {
    expect(
      linePoints([10], {
        maxValue: 10,
        xStart: 0,
        xEnd: 100,
        baselineY: 100,
        plotHeight: 50,
      }),
    ).toEqual([{ x: 50, y: 50 }])
    expect(
      linePoints([], { maxValue: 10, xStart: 0, xEnd: 100, baselineY: 100, plotHeight: 50 }),
    ).toEqual([])
  })

  it('面积多边形从基线起闭合并回到基线', () => {
    const polygon = areaPolygon(
      [
        { x: 0, y: 80 },
        { x: 50, y: 60 },
      ],
      100,
    )
    expect(polygon).toBe('0,100 0,80 50,60 50,100')
  })
})

describe('chartUtils.roundedTopBarPath', () => {
  it('高度为 0 时退化为直线', () => {
    expect(roundedTopBarPath({ x: 1, y: 2, width: 10, height: 0 })).toBe('M1,2h10')
  })

  it('正高度生成闭合 path', () => {
    const path = roundedTopBarPath({ x: 0, y: 10, width: 16, height: 20 })
    expect(path.startsWith('M0,30')).toBe(true)
    expect(path.endsWith('Z')).toBe(true)
    expect(path).toContain('Q0,10 4,10')
  })
})

describe('chartUtils.sparklinePoints', () => {
  it('自动缩放并保留 1px 内边距', () => {
    const points = sparklinePoints([1, 2, 3], 64, 22)
    expect(points).toBe('0,21 32,11 64,1')
  })

  it('空数组返回空字符串，单点居中', () => {
    expect(sparklinePoints([], 64, 22)).toBe('')
    expect(sparklinePoints([5], 64, 22)).toBe('32,11')
  })
})

describe('chartUtils.formatAxisTick', () => {
  it('大数用万，整数不带小数，非整数保留一位', () => {
    expect(formatAxisTick(10_000)).toBe('1万')
    expect(formatAxisTick(12_500)).toBe('1.3万')
    expect(formatAxisTick(50)).toBe('50')
    expect(formatAxisTick(2.5)).toBe('2.5')
  })
})