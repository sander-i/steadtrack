<script setup lang="ts">
import { computed } from 'vue'
import type { ProjectResponse } from '@/api/projects'
import type { OverdueStatsResponse } from '@/api/stats'
import { calcRatePercent, formatPercent, formatRatePercent, formatStatCount } from './statsFormat'
import { rankRateProjects, RATE_PANEL_LIMIT, RATE_PANEL_NOTE } from './projectSelection'

/**
 * 项目完成率 + 逾期分布（FR-STAT-06 / FR-STAT-08）。
 * 完成率分子分母来自项目列表的 doneItemCount / itemCount；逾期分布只保留 count > 0 的项目。
 * 项目列表已不是全量：完成率只展示有限条目（按完成率升序取前 20），全局页给出截断说明。
 */
const props = defineProps<{
  projects: ProjectResponse[]
  overdue: OverdueStatsResponse | null
  /** 全局作用域下项目总数超过面板上限时展示截断说明。 */
  showLimitNote?: boolean
}>()

interface RateRow {
  key: string
  name: string
  done: number | null
  total: number | null
  rate: number | null
}

const rows = computed<RateRow[]>(() =>
  rankRateProjects(
    props.projects.map((project) => ({
      key: project.key,
      name: project.name,
      done: project.doneItemCount ?? null,
      total: project.itemCount ?? null,
      rate: calcRatePercent(project.doneItemCount, project.itemCount),
    })),
    RATE_PANEL_LIMIT,
  ),
)

const overdueAllRows = computed(() =>
  (props.overdue?.byProject ?? []).filter((project) => project.count > 0),
)

const OVERDUE_PANEL_LIMIT = 3

const overdueRows = computed(() =>
  [...overdueAllRows.value]
    .sort((left, right) => right.count - left.count)
    .slice(0, OVERDUE_PANEL_LIMIT),
)

const overdueTruncated = computed(() => overdueAllRows.value.length > OVERDUE_PANEL_LIMIT)

const maxOverdue = computed(() =>
  overdueAllRows.value.reduce((max, project) => Math.max(max, project.count), 0),
)

function rateClass(rate: number | null): string {
  if (rate === null) {
    return ''
  }
  if (rate < 30) {
    return 'is-danger'
  }
  if (rate < 50) {
    return 'is-warn'
  }
  return ''
}

function overdueWidth(count: number): string {
  if (maxOverdue.value <= 0) {
    return '0%'
  }
  return `${(count / maxOverdue.value) * 100}%`
}

function formatDays(value: number | null | undefined): string {
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return '—'
  }
  return `${Number(value.toFixed(1))} 天`
}
</script>

<template>
  <div class="chart-card">
    <div class="chart-card__head">
      <div>
        <div class="chart-card__title">项目完成率</div>
        <div class="chart-card__sub">
          已完成 / 全部工作项 · 仅进行中项目（归档项目不参与夜间重建）
        </div>
        <div v-if="showLimitNote" class="chart-card__sub">{{ RATE_PANEL_NOTE }}</div>
      </div>
    </div>

    <div class="chart-card__body chart-card__body--pad">
      <div v-if="rows.length === 0" class="chart-empty">暂无进行中项目</div>
      <div v-else class="rate-list">
        <div v-for="row in rows" :key="row.key" class="rate-row" :title="`${row.name}：${formatRatePercent(row.done, row.total)}`">
          <div class="rate-row__name">
            <span class="rate-row__key">{{ row.key }}</span>
            <span>{{ row.name }}</span>
          </div>
          <div class="rate-row__bar">
            <i
              :class="rateClass(row.rate)"
              :style="{ width: `${row.rate ?? 0}%` }"
            />
          </div>
          <span class="rate-row__val">{{ formatRatePercent(row.done, row.total) }}</span>
          <span class="rate-row__sub">
            {{ formatStatCount(row.done) }}/{{ formatStatCount(row.total) }}
          </span>
        </div>
      </div>

      <div class="panel-divider" />
      <div class="panel-subtitle">
        逾期分布（项）
        <span v-if="overdueTruncated"> · 仅显示逾期最多的 {{ OVERDUE_PANEL_LIMIT }} 个项目</span>
      </div>
      <div v-if="overdueRows.length === 0" class="chart-empty">暂无逾期工作项</div>
      <div v-else class="overdue-bars">
        <div
          v-for="project in overdueRows"
          :key="project.projectKey"
          class="overdue-bar"
          :title="`${project.projectName}：逾期 ${project.count} / 未完成 ${project.openTotal}`"
        >
          <span class="overdue-bar__k">{{ project.projectKey }}</span>
          <div class="overdue-bar__track">
            <i :style="{ width: overdueWidth(project.count) }" />
          </div>
          <span class="overdue-bar__v">{{ project.count }}</span>
        </div>
      </div>

      <div class="overdue-summary">
        <div>
          <div class="overdue-summary__k">逾期总数</div>
          <div class="overdue-summary__v overdue-summary__v--danger">
            {{ formatStatCount(overdue?.count) }} 项
          </div>
        </div>
        <div>
          <div class="overdue-summary__k">逾期率</div>
          <div class="overdue-summary__v overdue-summary__v--danger">
            {{ formatPercent(overdue?.rate) }}
          </div>
          <div class="overdue-summary__note">
            = {{ formatStatCount(overdue?.count) }} ÷ 未完成
            {{ formatStatCount(overdue?.openTotal) }}
          </div>
        </div>
        <div>
          <div class="overdue-summary__k">平均逾期</div>
          <div class="overdue-summary__v">{{ formatDays(overdue?.avgDays) }}</div>
        </div>
      </div>
    </div>
  </div>
</template>