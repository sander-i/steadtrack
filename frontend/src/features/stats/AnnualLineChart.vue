<script setup lang="ts">
import { computed, ref } from 'vue'
import type { AnnualStatsYear } from '@/api/stats'
import {
  areaPolygon,
  formatAxisTick,
  linePoints,
  niceTicks,
  pointsAttr,
  type Point,
} from './chartUtils'

/**
 * 年度趋势：最近 5 年完成 / 新增双折线（FR-STAT-02）。
 * 完成线使用 --chart-1 并带 8% 面积；新增线使用 --chart-2 虚线。
 */
const props = defineProps<{
  years: AnnualStatsYear[]
  year: number
}>()

const CHART_WIDTH = 520
const CHART_HEIGHT = 200
const LEFT = 44
const RIGHT = 504
const TOP = 12
const BOTTOM = 174
const PLOT_HEIGHT = BOTTOM - TOP
const X_START = 58
const X_END = 492

interface YearPoint {
  year: number
  done: number
  created: number
}

const points = computed<YearPoint[]>(() =>
  props.years.map((entry) => ({
    year: entry.year,
    done: entry.doneCnt,
    created: entry.newCnt,
  })),
)

const maxima = computed(() =>
  points.value.reduce(
    (max, point) => Math.max(max, point.done, point.created),
    1,
  ),
)

const ticks = computed(() => niceTicks(maxima.value, 5))
const yMax = computed(() => ticks.value[ticks.value.length - 1] ?? 1)

function xAt(index: number): number {
  const count = points.value.length
  if (count <= 1) {
    return (X_START + X_END) / 2
  }
  return X_START + (index * (X_END - X_START)) / (count - 1)
}

function yAt(value: number): number {
  return BOTTOM - (Math.max(0, value) / yMax.value) * PLOT_HEIGHT
}

function tickY(tick: number): number {
  return yAt(tick)
}

const geometry = computed(() => ({
  maxValue: yMax.value,
  xStart: X_START,
  xEnd: X_END,
  baselineY: BOTTOM,
  plotHeight: PLOT_HEIGHT,
}))

const donePoints = computed<Point[]>(() =>
  points.value.length
    ? linePoints(
        points.value.map((point) => point.done),
        geometry.value,
      )
    : [],
)

const createdPoints = computed<Point[]>(() =>
  points.value.length
    ? linePoints(
        points.value.map((point) => point.created),
        geometry.value,
      )
    : [],
)

const doneArea = computed(() => areaPolygon(donePoints.value, BOTTOM))
const lastPoint = computed(() => points.value[points.value.length - 1] ?? null)
const lastDone = computed(() => donePoints.value[donePoints.value.length - 1] ?? null)
const lastCreated = computed(() => createdPoints.value[createdPoints.value.length - 1] ?? null)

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
  const x = Math.min(88, Math.max(12, (xAt(index) / CHART_WIDTH) * 100))
  const y = (yAt(Math.max(point.done, point.created)) / CHART_HEIGHT) * 100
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
        <div class="chart-card__title">年度趋势</div>
        <div class="chart-card__sub">
          完成 / 新增 · 最近 5 年 · {{ year }} 年视图
        </div>
      </div>
    </div>

    <div class="legend">
      <span class="legend__item">
        <i class="legend__swatch legend__swatch--line" style="background: var(--chart-1)" />
        完成
      </span>
      <span class="legend__item">
        <i class="legend__swatch legend__swatch--dash" />
        新增
      </span>
    </div>

    <div class="chart-card__body">
      <div v-if="points.length === 0" class="chart-empty">所选范围暂无年度数据</div>
      <div v-else class="chart-plot">
        <svg
          class="chart-svg"
          :viewBox="`0 0 ${CHART_WIDTH} ${CHART_HEIGHT}`"
          preserveAspectRatio="xMidYMid meet"
          role="img"
          aria-label="年度完成与新增折线图"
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
              {{ formatAxisTick(tick) }}
            </text>
          </g>
          <line class="axis-line" :x1="LEFT" :y1="BOTTOM" :x2="RIGHT" :y2="BOTTOM" />

          <polygon :points="doneArea" fill="var(--chart-1)" opacity=".08" />
          <polyline
            :points="pointsAttr(createdPoints)"
            fill="none"
            style="stroke: var(--chart-2)"
            stroke-width="2"
            stroke-dasharray="5 4"
            stroke-linejoin="round"
            stroke-linecap="round"
          />
          <polyline
            :points="pointsAttr(donePoints)"
            fill="none"
            style="stroke: var(--chart-1)"
            stroke-width="2"
            stroke-linejoin="round"
            stroke-linecap="round"
          />

          <g v-for="(point, index) in points" :key="point.year">
            <circle
              :cx="xAt(index)"
              :cy="yAt(point.done)"
              r="4"
              fill="var(--chart-1)"
              stroke="#fff"
              stroke-width="2"
            />
            <circle
              :cx="xAt(index)"
              :cy="yAt(point.created)"
              r="3.5"
              fill="var(--chart-2)"
              stroke="#fff"
              stroke-width="2"
            />
            <text
              class="tick-label"
              :x="xAt(index)"
              :y="BOTTOM + 16"
              text-anchor="middle"
            >
              {{ point.year }}
            </text>
            <rect
              class="hit"
              :x="xAt(index) - 26"
              :y="TOP"
              width="52"
              :height="PLOT_HEIGHT"
              @mouseenter="onEnter(index)"
              @mouseleave="onLeave"
            />
          </g>

          <template v-if="lastPoint && lastDone && lastCreated">
            <text
              class="val-label"
              :x="lastDone.x + 6"
              :y="lastDone.y + 14"
              text-anchor="start"
            >
              {{ lastPoint.done }}
            </text>
            <text
              class="val-label"
              :x="lastCreated.x + 6"
              :y="Math.max(12, lastCreated.y - 6)"
              text-anchor="start"
            >
              {{ lastPoint.created }}
            </text>
          </template>
        </svg>

        <div v-if="hovered" class="viz-tip" :style="tipStyle">
          <div class="viz-tip__title">{{ hovered.year }} 年</div>
          <div class="viz-tip__row">
            <i class="viz-tip__dot" style="background: var(--chart-1)" />
            完成
            <b>{{ hovered.done }}</b>
          </div>
          <div class="viz-tip__row">
            <i class="viz-tip__dot" style="background: var(--chart-2)" />
            新增
            <b>{{ hovered.created }}</b>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>