// SPDX-License-Identifier: MIT
/**
 * 手写 SVG 图表的纯几何函数（无 Vue / DOM 依赖，便于 Vitest 覆盖）。
 *
 * 坐标系约定：y 轴向下，`baselineY` 是数值 0 的基线，`plotHeight` 为正数。
 */

export interface Point {
  x: number
  y: number
}

export interface BarGeometry {
  x: number
  y: number
  width: number
  height: number
}

export interface StackedSegment extends BarGeometry {
  value: number
  /** 在入参数组中的序号（0 = 最底层）。 */
  index: number
  /** 该段底部距离基线的像素高度。 */
  offset: number
}

export interface BarOptions {
  x: number
  width: number
  baselineY: number
  plotHeight: number
}

export interface StackOptions extends BarOptions {
  /** 段与段之间的间隙（px）；只作用于非顶层段。 */
  gap?: number
}

export interface LineOptions {
  maxValue: number
  xStart: number
  xEnd: number
  baselineY: number
  plotHeight: number
}

function round(value: number, precision = 3): number {
  const factor = 10 ** precision
  return Math.round(value * factor) / factor
}

function safeMax(maxValue: number): number {
  return Number.isFinite(maxValue) && maxValue > 0 ? maxValue : 1
}

/**
 * 生成「好看」的 y 轴刻度：步长取 1 / 2 / 2.5 / 5 / 10 × 10^n。
 * 最大值为 0 或非法时退化为 0..(tickCount-1) 的整数刻度。
 */
export function niceTicks(maxValue: number, tickCount = 5): number[] {
  const count = Math.max(2, Math.floor(tickCount))
  if (!Number.isFinite(maxValue) || maxValue <= 0) {
    return Array.from({ length: count }, (_, index) => index)
  }

  const roughStep = maxValue / (count - 1)
  const magnitude = 10 ** Math.floor(Math.log10(roughStep))
  const normalized = roughStep / magnitude
  const niceResidual =
    normalized <= 1 ? 1 : normalized <= 2 ? 2 : normalized <= 2.5 ? 2.5 : normalized <= 5 ? 5 : 10
  const step = niceResidual * magnitude
  const top = Math.ceil(maxValue / step) * step
  const ticks: number[] = []
  for (let value = 0; value <= top + step * 1e-9; value += step) {
    ticks.push(round(value, 6))
  }
  return ticks
}

/** 单柱几何：value 映射为高度，y 为柱顶。 */
export function barGeometry(value: number, maxValue: number, options: BarOptions): BarGeometry {
  const height = (Math.max(0, Number.isFinite(value) ? value : 0) / safeMax(maxValue)) * options.plotHeight
  return {
    x: options.x,
    y: options.baselineY - height,
    width: options.width,
    height,
  }
}

/**
 * 堆叠柱：values 从底到顶依次堆叠，返回每段矩形。
 * 非顶层段高度减去 gap，形成段间空隙。
 */
export function stackedBars(
  values: readonly number[],
  maxValue: number,
  options: StackOptions,
): StackedSegment[] {
  const max = safeMax(maxValue)
  const gap = Math.max(0, options.gap ?? 0)
  let offset = 0
  return values.map((value, index) => {
    const safeValue = Math.max(0, Number.isFinite(value) ? value : 0)
    const rawHeight = (safeValue / max) * options.plotHeight
    const isTop = index === values.length - 1
    const height = Math.max(0, rawHeight - (isTop ? 0 : gap))
    const segment: StackedSegment = {
      value: safeValue,
      index,
      offset,
      x: options.x,
      y: options.baselineY - offset - height,
      width: options.width,
      height,
    }
    offset += rawHeight
    return segment
  })
}

/** 折线点：首尾对齐 xStart / xEnd，数值按 maxValue 映射到绘图区高度。 */
export function linePoints(values: readonly number[], options: LineOptions): Point[] {
  const count = values.length
  if (count === 0) {
    return []
  }
  const max = safeMax(options.maxValue)
  const step = count > 1 ? (options.xEnd - options.xStart) / (count - 1) : 0
  return values.map((value, index) => {
    const safeValue = Math.min(max, Math.max(0, Number.isFinite(value) ? value : 0))
    const x = count > 1 ? options.xStart + index * step : (options.xStart + options.xEnd) / 2
    return {
      x: round(x),
      y: round(options.baselineY - (safeValue / max) * options.plotHeight),
    }
  })
}

/** `Point[]` → SVG `points` 属性文本。 */
export function pointsAttr(points: readonly Point[]): string {
  return points.map((point) => `${point.x},${point.y}`).join(' ')
}

/** 完成折线的面积多边形（底边回到 baselineY）。 */
export function areaPolygon(points: readonly Point[], baselineY: number): string {
  const first = points[0]
  const last = points[points.length - 1]
  if (!first || !last) {
    return ''
  }
  return `${first.x},${round(baselineY)} ${pointsAttr(points)} ${last.x},${round(baselineY)}`
}

/**
 * 柱顶 4px 圆角、底部直角的 path（原型 barPath 的等价实现）。
 * 高度 ≤ 0.5 时退化为不可见直线。
 */
export function roundedTopBarPath(bar: BarGeometry, radius = 4): string {
  const { x, y, width, height } = bar
  if (height <= 0.5) {
    return `M${round(x)},${round(y + height)}h${round(width)}`
  }
  const r = Math.max(0, Math.min(radius, height, width / 2))
  const bottom = y + height
  return [
    `M${round(x)},${round(bottom)}`,
    `L${round(x)},${round(y + r)}`,
    `Q${round(x)},${round(y)} ${round(x + r)},${round(y)}`,
    `L${round(x + width - r)},${round(y)}`,
    `Q${round(x + width)},${round(y)} ${round(x + width)},${round(y + r)}`,
    `L${round(x + width)},${round(bottom)}`,
    'Z',
  ].join('')
}

/** KPI 迷你折线：自动按自身 min/max 缩放，缺失值需调用方先过滤。 */
export function sparklinePoints(
  values: readonly number[],
  width: number,
  height: number,
  padding = 1,
): string {
  const numbers = values.filter((value) => Number.isFinite(value))
  if (numbers.length === 0) {
    return ''
  }
  if (numbers.length === 1) {
    return `${round(width / 2)},${round(height / 2)}`
  }
  const min = Math.min(...numbers)
  const max = Math.max(...numbers)
  const range = max - min
  const usableHeight = Math.max(0, height - padding * 2)
  return numbers
    .map((value, index) => {
      const x = (index / (numbers.length - 1)) * width
      const ratio = range === 0 ? 0.5 : (value - min) / range
      const y = padding + (1 - ratio) * usableHeight
      return `${round(x)},${round(y)}`
    })
    .join(' ')
}

/** 坐标轴刻度文本：≥ 10000 用「万」，非整数保留一位小数。 */
export function formatAxisTick(value: number): string {
  if (!Number.isFinite(value)) {
    return ''
  }
  if (Math.abs(value) >= 10_000) {
    const scaled = value / 10_000
    return `${Number(scaled.toFixed(1))}万`
  }
  if (Number.isInteger(value)) {
    return String(value)
  }
  return String(Number(value.toFixed(1)))
}