<script setup lang="ts">
import type { MonthlyStatsPoint } from '@/api/stats'
import { formatMonthLabel, formatPercent } from './statsFormat'

/** 月度口径明细表（FR-STAT-03）：完成次数与去重完成数分列展示。 */
defineProps<{
  months: MonthlyStatsPoint[]
}>()
</script>

<template>
  <div class="chart-card">
    <div class="chart-card__head">
      <div>
        <div class="chart-card__title">月度口径明细</div>
        <div class="chart-card__sub">
          完成率 = 去重完成项数 ÷（期初未完成 + 新增），上限 100%；期初未完成取上月最后一日仍处于待办/进行中的项数，不含已取消
        </div>
      </div>
      <div class="chart-card__tools">
        <span class="panel-subtitle" style="margin-bottom: 0">单位：项</span>
      </div>
    </div>

    <div class="chart-card__body">
      <div class="table-scroll">
        <table class="stat-table">
          <thead>
            <tr>
              <th>月份</th>
              <th>新增</th>
              <th>完成次数</th>
              <th>去重完成数</th>
              <th>期初未完成</th>
              <th>完成率</th>
              <th>重开</th>
              <th>逾期</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="month in months" :key="month.month">
              <td>{{ formatMonthLabel(month.month) }}</td>
              <td>{{ month.newCnt }}</td>
              <td class="is-done">{{ month.doneCnt }}</td>
              <td>{{ month.doneItemCnt }}</td>
              <td>{{ month.openingCnt }}</td>
              <td>
                <span class="rate-cell">
                  <span class="rate-cell__bar">
                    <i :style="{ width: `${(month.doneRate ?? 0) * 100}%` }" />
                  </span>
                  {{ formatPercent(month.doneRate) }}
                </span>
              </td>
              <td>{{ month.reopenCnt }}</td>
              <td :class="{ muted: month.overdueCnt === 0 }">{{ month.overdueCnt }}</td>
            </tr>
            <tr v-if="months.length === 0">
              <td colspan="8" class="chart-empty">所选范围暂无月度数据</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p class="table-note">
        完成率分子按工作项去重，与「完成次数」不同；全年完成率按「全年去重完成项数 ÷（1 月期初 +
        全年新增）」计算，与 12 个月逐月完成率之和不同，这是口径定义，不是数据错误。
      </p>
    </div>
  </div>
</template>