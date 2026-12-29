<script setup lang="ts">
import { computed } from 'vue'
import type { CycleStatsResponse } from '@/api/stats'
import type { WorkItemType } from '@/api/workitems'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import { durationParts, formatPercent, formatStatCount } from './statsFormat'

/**
 * 类型平均周期 + 重开统计（FR-STAT-04 / FR-STAT-05）。
 * 中位数与 P90 均以「创建 → 最终完成」为口径；类型条使用 chart 三色。
 */
const props = defineProps<{
  cycle: CycleStatsResponse | null
}>()

const TYPE_COLOR: Record<WorkItemType, string> = {
  REQUIREMENT: 'var(--chart-1)',
  BUG: 'var(--chart-2)',
  TASK: 'var(--chart-3)',
}

interface CycleRow {
  type: WorkItemType
  medianHours: number | null
  p90Hours: number | null
  count: number
  median: { value: string; unit: string }
  p90: { value: string; unit: string }
  width: number
  color: string
}

const rows = computed<CycleRow[]>(() => {
  const types = props.cycle?.types ?? []
  const maxMedian = types.reduce(
    (max, entry) => Math.max(max, entry.medianHours ?? 0),
    0,
  )
  return types.map((entry) => ({
    type: entry.type,
    medianHours: entry.medianHours,
    p90Hours: entry.p90Hours,
    count: entry.count,
    median: durationParts(entry.medianHours),
    p90: durationParts(entry.p90Hours),
    width:
      entry.medianHours !== null && maxMedian > 0
        ? (entry.medianHours / maxMedian) * 100
        : 0,
    color: TYPE_COLOR[entry.type],
  }))
})

const reopens = computed(() => props.cycle?.reopens ?? null)
</script>

<template>
  <div class="chart-card">
    <div class="chart-card__head">
      <div>
        <div class="chart-card__title">类型平均周期</div>
        <div class="chart-card__sub">
          创建 → 最终完成 · 中位数，括号内为样本数（FR-STAT-04）
        </div>
      </div>
    </div>

    <div class="chart-card__body chart-card__body--pad">
      <div v-if="rows.length === 0" class="chart-empty">所选范围暂无周期样本</div>
      <div v-else class="cycle-list">
        <div v-for="row in rows" :key="row.type" class="cycle-row">
          <ItemTypeTag :type="row.type" />
          <div>
            <div class="cycle-row__val">
              {{ row.median.value }}<small v-if="row.median.unit">{{ row.median.unit }}</small>
              <span class="cycle-row__meta">
                P90 {{ row.p90.value }}{{ row.p90.unit }} · 样本
                {{ formatStatCount(row.count) }}
              </span>
            </div>
            <div class="cycle-row__track">
              <i :style="{ width: `${row.width}%`, background: row.color }" />
            </div>
          </div>
        </div>
      </div>

      <div class="reopen-block">
        <div class="reopen-block__title">重开情况（FR-STAT-05）</div>
        <div class="reopen-grid">
          <div>
            <div class="reopen-grid__k">重开次数</div>
            <div class="reopen-grid__v">{{ formatStatCount(reopens?.count) }} 次</div>
          </div>
          <div>
            <div class="reopen-grid__k">重开率</div>
            <div class="reopen-grid__v">{{ formatPercent(reopens?.rate) }}</div>
          </div>
          <div>
            <div class="reopen-grid__k">重开后再完成</div>
            <div class="reopen-grid__v">{{ formatStatCount(reopens?.redone) }} 项</div>
          </div>
        </div>
        <p class="reopen-note">
          重开 = done → doing。重开后再完成，两个 done 区间各计一次完成数，因此完成数可能大于工作项数。
        </p>
      </div>
    </div>
  </div>
</template>