<script setup lang="ts">
import { computed } from 'vue'
import type { WorklogStatsResponse } from '@/api/stats'
import {
  formatHours,
  formatMonthLabel,
  formatPercent,
  formatStatCount,
} from './statsFormat'

/**
 * 工时分析（STEADTRACK-25）：实时汇总 worklog，给出年度趋势、成员/项目分布与预估偏差。
 *
 * 与 stat_daily 快照口径独立；数据直接来自 worklog 表，无需重建统计。
 */
const props = defineProps<{
  stats: WorklogStatsResponse | null
  pending?: boolean
  /** 全局聚合时展示项目分布；单项目页内该维度恒为本项目，隐藏。 */
  showProjectBreakdown?: boolean
}>()

const totals = computed(() => props.stats?.totals ?? null)
const totalHours = computed(() => totals.value?.totalHours ?? 0)
const hasData = computed(() => totalHours.value > 0 || (totals.value?.worklogCount ?? 0) > 0)
const months = computed(() => props.stats?.months ?? [])
const maxMonthHours = computed(() => Math.max(1, ...months.value.map((month) => month.hours)))
const byUser = computed(() => props.stats?.byUser ?? [])
const projectRows = computed(() =>
  (props.stats?.byProject ?? []).filter((project) => project.hours > 0),
)

function compactHours(hours: number): string {
  return formatHours(hours).replace(/\s*小时$/, '')
}

const estimateCard = computed<{ value: string; sub: string }>(() => {
  const t = totals.value
  if (!t || t.estimatedItemCount === 0) {
    return { value: '未填写预估', sub: '已登记工时的工作项均无预估' }
  }
  const base = `预估 ${formatHours(t.estimateHours)} · 已估 ${formatStatCount(t.estimatedItemCount)} 项`
  if (t.estimateVarianceHours === null) {
    return { value: formatHours(t.estimateHours), sub: base }
  }
  if (t.estimateVarianceHours === 0) {
    return { value: '与预估持平', sub: base }
  }
  const higher = t.estimateVarianceHours > 0
  const rateText =
    t.estimateVarianceRate === null ? '' : ` · 偏差率 ${formatPercent(t.estimateVarianceRate)}`
  return {
    value: `${higher ? '超出' : '低于'} ${formatHours(Math.abs(t.estimateVarianceHours))}`,
    sub: `${base}${rateText}`,
  }
})

interface WorklogInsight {
  key: string
  text: string
}

/** 自动分析结论：高峰月、核心成员、主要项目与预估偏差。 */
const insights = computed<WorklogInsight[]>(() => {
  const list: WorklogInsight[] = []
  if (!hasData.value) {
    return list
  }
  const peak = months.value.reduce<(typeof months.value)[number] | null>(
    (best, month) => (!best || month.hours > best.hours ? month : best),
    null,
  )
  if (peak && peak.hours > 0) {
    const share = totalHours.value > 0 ? peak.hours / totalHours.value : null
    list.push({
      key: 'peak',
      text: `工时高峰在 ${formatMonthLabel(peak.month)}（${formatHours(peak.hours)}，占全年 ${formatPercent(share)}）`,
    })
  }
  const topUser = byUser.value[0]
  if (topUser) {
    list.push({
      key: 'user',
      text: `投入最多成员：${topUser.userName || `用户 ${topUser.userId}`}（${formatHours(topUser.hours)}，占 ${formatPercent(topUser.share)}）`,
    })
  }
  if (props.showProjectBreakdown) {
    const topProject = projectRows.value[0]
    if (topProject) {
      list.push({
        key: 'project',
        text: `工时最高项目：${topProject.projectKey} · ${topProject.projectName}（${formatHours(topProject.hours)}，占 ${formatPercent(topProject.share)}）`,
      })
    }
  }
  const t = totals.value
  if (t && t.estimateVarianceHours !== null) {
    if (t.estimateVarianceHours === 0) {
      list.push({ key: 'estimate', text: '实际工时与预估持平' })
    } else {
      const higher = t.estimateVarianceHours > 0
      const rateText =
        t.estimateVarianceRate === null ? '' : `（${formatPercent(t.estimateVarianceRate)}）`
      list.push({
        key: 'estimate',
        text: `实际工时${higher ? '超出' : '低于'}预估 ${formatHours(Math.abs(t.estimateVarianceHours))}${rateText}`,
      })
    }
  }
  return list
})
</script>

<template>
  <div class="chart-card worklog-panel">
    <div class="chart-card__head">
      <div>
        <div class="chart-card__title">工时分析</div>
        <div class="chart-card__sub">
          按自然年实时汇总 worklog：月度趋势、成员/项目分布与预估偏差（STEADTRACK-25）
        </div>
      </div>
    </div>

    <div class="chart-card__body chart-card__body--pad">
      <el-skeleton v-if="pending" :rows="5" animated />
      <div v-else-if="!hasData" class="chart-empty">所选范围暂无工时记录</div>
      <template v-else>
        <div class="worklog-summary">
          <div class="worklog-summary__item">
            <div class="worklog-summary__k">年度总工时</div>
            <div class="worklog-summary__v">{{ formatHours(totalHours) }}</div>
          </div>
          <div class="worklog-summary__item">
            <div class="worklog-summary__k">登记条数</div>
            <div class="worklog-summary__v">{{ formatStatCount(totals?.worklogCount) }} 条</div>
          </div>
          <div class="worklog-summary__item">
            <div class="worklog-summary__k">参与成员</div>
            <div class="worklog-summary__v">{{ formatStatCount(totals?.userCount) }} 人</div>
          </div>
          <div class="worklog-summary__item">
            <div class="worklog-summary__k">有工时工作项</div>
            <div class="worklog-summary__v">{{ formatStatCount(totals?.itemCount) }} 项</div>
          </div>
          <div class="worklog-summary__item">
            <div class="worklog-summary__k">预估偏差</div>
            <div class="worklog-summary__v">{{ estimateCard.value }}</div>
            <div class="worklog-summary__sub">{{ estimateCard.sub }}</div>
          </div>
        </div>

        <ul v-if="insights.length > 0" class="worklog-insights" aria-label="工时自动分析">
          <li v-for="insight in insights" :key="insight.key" class="worklog-insights__item">
            {{ insight.text }}
          </li>
        </ul>

        <div class="worklog-section">
          <div class="worklog-section__title">月度工时分布</div>
          <div class="worklog-months" role="img" aria-label="月度工时分布柱状图">
            <div
              v-for="month in months"
              :key="month.month"
              class="worklog-month"
              :title="`${month.month}：${formatHours(month.hours)}，${month.worklogCount} 条登记，${month.itemCount} 个工作项`"
            >
              <div class="worklog-month__value">
                {{ month.hours > 0 ? compactHours(month.hours) : '' }}
              </div>
              <div class="worklog-month__track">
                <i
                  :class="{ 'is-empty': month.hours <= 0 }"
                  :style="{
                    height:
                      month.hours > 0
                        ? `${Math.max(3, (month.hours / maxMonthHours) * 100)}%`
                        : '0%',
                  }"
                />
              </div>
              <div class="worklog-month__label">{{ formatMonthLabel(month.month) }}</div>
            </div>
          </div>
        </div>

        <div class="worklog-grid">
          <div class="worklog-section">
            <div class="worklog-section__title">成员工时排行</div>
            <div class="worklog-list">
              <div v-for="(user, index) in byUser" :key="user.userId" class="worklog-row">
                <div class="worklog-row__head">
                  <span class="worklog-row__rank">{{ index + 1 }}</span>
                  <span class="worklog-row__name">
                    {{ user.userName || `用户 ${user.userId}` }}
                  </span>
                  <span class="worklog-row__val">{{ formatHours(user.hours) }}</span>
                </div>
                <div class="worklog-row__bar">
                  <i :style="{ width: `${Math.min(100, Math.max(0, (user.share ?? 0) * 100))}%` }" />
                </div>
                <div class="worklog-row__meta">
                  登记 {{ formatStatCount(user.worklogCount) }} 条 · {{ formatStatCount(user.itemCount) }}
                  个工作项 · 占比 {{ formatPercent(user.share) }}
                </div>
              </div>
            </div>
          </div>

          <div v-if="showProjectBreakdown" class="worklog-section">
            <div class="worklog-section__title">项目工时分布</div>
            <div v-if="projectRows.length > 0" class="worklog-list">
              <div
                v-for="project in projectRows"
                :key="project.projectKey"
                class="worklog-row"
              >
                <div class="worklog-row__head">
                  <span class="worklog-row__key">{{ project.projectKey }}</span>
                  <span class="worklog-row__name">{{ project.projectName }}</span>
                  <span class="worklog-row__val">{{ formatHours(project.hours) }}</span>
                </div>
                <div class="worklog-row__bar">
                  <i
                    :style="{
                      width: `${Math.min(100, Math.max(0, (project.share ?? 0) * 100))}%`,
                    }"
                  />
                </div>
                <div class="worklog-row__meta">
                  {{ formatStatCount(project.userCount) }} 人 · 登记
                  {{ formatStatCount(project.worklogCount) }} 条 · 占比
                  {{ formatPercent(project.share) }}
                </div>
              </div>
            </div>
            <div v-else class="chart-empty">所选范围暂无项目工时</div>
          </div>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.worklog-summary {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
}

.worklog-summary__item {
  min-width: 0;
  padding: 10px 12px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.worklog-summary__k {
  font-size: 11.5px;
  color: var(--n-500);
}

.worklog-summary__v {
  margin-top: 4px;
  font-size: 17px;
  font-weight: 600;
  color: var(--n-800);
  font-variant-numeric: tabular-nums;
}

.worklog-summary__sub {
  margin-top: 2px;
  font-size: 11px;
  line-height: 16px;
  color: var(--n-500);
}

.worklog-insights {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 12px 0 0;
  padding: 0;
  list-style: none;
}

.worklog-insights__item {
  padding: 4px 9px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-100, var(--n-200));
  border-radius: var(--r-full);
}

.worklog-section {
  margin-top: 16px;
  min-width: 0;
}

.worklog-section__title {
  margin-bottom: 8px;
  font-size: 11.5px;
  color: var(--n-500);
}

.worklog-months {
  display: grid;
  grid-template-columns: repeat(12, minmax(0, 1fr));
  gap: 6px;
  align-items: end;
}

.worklog-month {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  min-width: 0;
}

.worklog-month__value {
  height: 16px;
  font-size: 11px;
  color: var(--n-600);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.worklog-month__track {
  display: flex;
  align-items: flex-end;
  width: 100%;
  max-width: 34px;
  height: 112px;
  background: var(--n-100);
  border-radius: var(--r-sm);
  overflow: hidden;
}

.worklog-month__track i {
  display: block;
  width: 100%;
  background: var(--chart-1);
  border-radius: var(--r-sm) var(--r-sm) 0 0;
}

.worklog-month__label {
  font-size: 11px;
  color: var(--n-500);
  white-space: nowrap;
}

.worklog-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 24px;
}

.worklog-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.worklog-row__head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.worklog-row__rank {
  width: 18px;
  height: 18px;
  flex: none;
  display: grid;
  place-items: center;
  font-size: 11px;
  font-weight: 600;
  color: var(--n-500);
  background: var(--n-100);
  border-radius: 50%;
}

.worklog-row__key {
  flex: none;
  padding: 0 5px;
  font-family: var(--font-mono);
  font-size: 11px;
  line-height: 17px;
  color: var(--brand-700);
  background: var(--brand-50);
  border-radius: var(--r-xs);
}

.worklog-row__name {
  min-width: 0;
  overflow: hidden;
  color: var(--n-700);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.worklog-row__val {
  margin-left: auto;
  flex: none;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--n-700);
  font-variant-numeric: tabular-nums;
}

.worklog-row__bar {
  height: 6px;
  margin-top: 5px;
  background: var(--n-100);
  border-radius: var(--r-full);
  overflow: hidden;
}

.worklog-row__bar i {
  display: block;
  height: 100%;
  background: var(--chart-1);
  border-radius: var(--r-full);
}

.worklog-row__meta {
  margin-top: 3px;
  font-size: 11px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

@media (max-width: 1180px) {
  .worklog-summary {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 760px) {
  .worklog-summary {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .worklog-grid {
    grid-template-columns: 1fr;
  }

  .worklog-months {
    gap: 3px;
  }
}
</style>
