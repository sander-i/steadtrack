<script setup lang="ts">
import { computed, ref } from 'vue'
import type { MonthlyStatsPoint, StatsByType } from '@/api/stats'
import type { WorkItemType } from '@/api/workitems'
import {
  linePoints,
  niceTicks,
  pointsAttr,
  roundedTopBarPath,
  stackedBars,
  type StackedSegment,
} from './chartUtils'
import { formatMonthLabel, formatPercent } from './statsFormat'

/**
 * 月度完成与新增：完成按类型堆叠柱 + 新增折线（FR-STAT-01/02）。
 * 柱色使用 tokens.css 的 --chart-1/2/3；新增线使用 --chart-ink，避免与 Bug 色混淆。
 */
const props = defineProps<{
  months: MonthlyStatsPoint[]
  year: number
}>()

const CHART_WIDTH = 720
const CHART_HEIGHT = 218
const LEFT = 44
const RIGHT = 708
const TOP = 10
const BOTTOM = 172
const PLOT_HEIGHT = BOTTOM - TOP
const BAR_WIDTH = 20
const SERIES: ReadonlyArray<{ type: WorkItemType; label: string; color: string }> = [
  { type: 'REQUIREMENT', label: '需求', color: 'var(--chart-1)' },
  { type: 'BUG', label: 'Bug', color: 'var(--chart-2)' },
  { type: 'TASK', label: '任务', color: 'var(--chart-3)' },
]

interface MonthPoint {
  month: string
  byType: StatsByType
  doneTotal: number
  newCnt: number
  doneRate: number | null
}

const points = computed<MonthPoint[]>(() =>
  props.months.map((month) => ({
    month: month.month,
    byType: month.byType,
    doneTotal: SERIES.reduce((sum, series) => sum + (month.byType[series.type] ?? 0), 0),
    newCnt: month.newCnt,
    doneRate: month.doneRate,
  })),
)

const maxima = computed(() => {
  const done = points.value.reduce((max, point) => Math.max(max, point.doneTotal), 0)
  const created = points.value.reduce((max, point) => Math.max(max, point.newCnt), 0)
  return Math.max(done, created, 1)
})

const ticks = computed(() => niceTicks(maxima.value, 5))
const yMax = computed(() => ticks.value[ticks.value.length - 1] ?? 1)
const groupWidth = computed(() => (RIGHT - LEFT) / Math.max(1, points.value.length))

function centerX(index: number): number {
  return LEFT + (index + 0.5) * groupWidth.value
}

function barX(index: number): number {
  return centerX(index) - BAR_WIDTH / 2
}

function yFor(value: number): number {
  return BOTTOM - (Math.max(0, value) / yMax.value) * PLOT_HEIGHT
}

function tickY(tick: number): number {
  return yFor(tick)
}

function segmentsFor(index: number): StackedSegment[] {
  const month = points.value[index]
  const values = SERIES.map((series) => month?.byType[series.type] ?? 0)
  return stackedBars(values, yMax.value, {
    x: barX(index),
    width: BAR_WIDTH,
    baselineY: BOTTOM,
    plotHeight: PLOT_HEIGHT,
    gap: 1,
  })
}

/** 只有最顶层非零段做 4px 圆角，内部段保持直角。 */
function barPath(segments: StackedSegment[], segment: StackedSegment): string {
  let topIndex = -1
  for (const entry of segments) {
    if (entry.height > 0.5) {
      topIndex = entry.index
    }
  }
  return roundedTopBarPath(segment, segment.index === topIndex ? 4 : 0)
}

const newPoints = computed(() => {
  const count = points.value.length
  if (count === 0) {
    return []
  }
  return linePoints(
    points.value.map((point) => point.newCnt),
    {
      maxValue: yMax.value,
      xStart: centerX(0),
      xEnd: centerX(count - 1),
      baselineY: BOTTOM,
      plotHeight: PLOT_HEIGHT,
    },
  )
})

const maxDoneIndex = computed(() => {
  let index = 0
  let max = -1
  points.value.forEach((point, pointIndex) => {
    if (point.doneTotal > max) {
      max = point.doneTotal
      index = pointIndex
    }
  })
  return index
})

const maxDoneValue = computed(() => points.value[maxDoneIndex.value]?.doneTotal ?? 0)

const hoveredIndex = ref<number | null>(null)
const hovered = computed(() => {
  const index = hoveredIndex.value
  return index === null ? null : (points.value[index] ?? null)
})

const tipStyle = computed(() => {
  const index = hoveredIndex.value
  if (index === null) {
    return {}
  }
  const point = points.value[index]
  if (!point) {
    return {}
  }
  const x = Math.min(88, Math.max(12, (centerX(index) / CHART_WIDTH) * 100))
  const y = (yFor(point.doneTotal) / CHART_HEIGHT) * 100
  return { left: `${x}%`, top: `${y}%` }
})

function onEnter(index: number): void {
  hoveredIndex.value = index
}

function onLeave(): void {
  hoveredIndex.value = null
}
</script>

<template>
  <div class="chart-card">
    <div class="chart-card__head">
      <div>
        <div class="chart-card__title">月度完成与新增</div>
        <div class="chart-card__sub">
          {{ year }} 年 · 完成按类型堆叠（次数）· 单位：项
        </div>
      </div>
    </div>

    <div class="legend">
      <span v-for="series in SERIES" :key="series.type" class="legend__item">
        <i class="legend__swatch" :style="{ background: series.color }" />
        {{ series.label }}
      </span>
      <span class="legend__item">
        <i class="legend__swatch legend__swatch--line" style="background: var(--chart-ink)" />
        新增（线）
      </span>
      <span class="legend__note">悬停查看当月明细</span>
    </div>

    <div class="chart-card__body">
      <div v-if="points.length === 0" class="chart-empty">所选范围暂无月度数据</div>
      <div v-else class="chart-plot">
        <svg
          class="chart-svg"
          :viewBox="`0 0 ${CHART_WIDTH} ${CHART_HEIGHT}`"
          preserveAspectRatio="xMidYMid meet"
          role="img"
          aria-label="月度完成与新增柱状图"
        >
          <g>
            <line
              v-for="tick in ticks"
              :key="`grid-${tick}`"
              class="grid-line"
              :x1="LEFT"
              :y1="tickY(tick)"
              :x2="RIGHT"
              :y2="tickY(tick)"
            />
            <text
              v-for="tick in ticks"
              :key="`tick-${tick}`"
              class="tick-label"
              :x="LEFT - 8"
              :y="tickY(tick) + 3.5"
              text-anchor="end"
            >
              {{ tick }}
            </text>
          </g>
          <line class="axis-line" :x1="LEFT" :y1="BOTTOM" :x2="RIGHT" :y2="BOTTOM" />

          <g v-for="(point, index) in points" :key="point.month">
            <path
              v-for="segment in segmentsFor(index)"
              v-show="segment.height > 0.5"
              :key="`seg-${segment.index}`"
              class="bar"
              :d="barPath(segmentsFor(index), segment)"
              :style="{ fill: SERIES[segment.index]?.color }"
            />
            <text
              class="tick-label"
              :x="centerX(index)"
              :y="BOTTOM + 16"
              text-anchor="middle"
            >
              {{ formatMonthLabel(point.month) }}
            </text>
            <rect
              class="hit"
              :x="LEFT + index * groupWidth"
              :y="TOP"
              :width="groupWidth"
              :height="PLOT_HEIGHT"
              @mouseenter="onEnter(index)"
              @mouseleave="onLeave"
            />
          </g>

          <polyline
            :points="pointsAttr(newPoints)"
            fill="none"
            style="stroke: var(--chart-ink)"
            stroke-width="2"
            stroke-dasharray="5 4"
            stroke-linecap="round"
            stroke-linejoin="round"
          />
          <circle
            v-for="(point, index) in newPoints"
            :key="`new-${index}`"
            :cx="point.x"
            :cy="point.y"
            r="3.5"
            fill="var(--n-700)"
            stroke="#fff"
            stroke-width="2"
          />

          <text
            v-if="maxDoneValue > 0"
            class="val-label"
            :x="centerX(maxDoneIndex)"
            :y="Math.max(12, yFor(maxDoneValue) - 6)"
            text-anchor="middle"
          >
            {{ maxDoneValue }}
          </text>
        </svg>

        <div v-if="hovered" class="viz-tip" :style="tipStyle">
          <div class="viz-tip__title">
            {{ year }} 年 {{ formatMonthLabel(hovered.month) }}
          </div>
          <div v-for="series in SERIES" :key="series.type" class="viz-tip__row">
            <i class="viz-tip__dot" :style="{ background: series.color }" />
            {{ series.label }}
            <b>{{ hovered.byType[series.type] ?? 0 }}</b>
          </div>
          <div class="viz-tip__row">
            <i class="viz-tip__dot" style="background: var(--chart-ink)" />
            新增
            <b>{{ hovered.newCnt }}</b>
          </div>
          <div class="viz-tip__row">
            完成率
            <b>{{ formatPercent(hovered.doneRate) }}</b>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>