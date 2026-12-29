<script setup lang="ts">
import { computed } from 'vue'
import type { VerificationStatsResponse } from '@/api/workitems'

/**
 * BUG 验收统计（STEADTRACK-20）：验证通过率 + 平均验收时长。
 *
 * 数据来自 work_item_verification，按提交时间落在所选年份过滤；
 * 与 FR-STAT-* 的 stat_daily 快照口径独立，页面标题已注明。
 */
const props = defineProps<{
  stats: VerificationStatsResponse | null
  pending?: boolean
}>()

const total = computed(() => props.stats?.total ?? 0)
const passRate = computed(() => {
  const value = props.stats?.passRate
  return value === null || value === undefined ? '—' : `${value.toFixed(2)}%`
})
const avgDuration = computed(() => {
  const value = props.stats?.avgDurationHours
  return value === null || value === undefined ? '—' : `${value.toFixed(2)} 小时`
})
</script>

<template>
  <div class="chart-card">
    <div class="chart-card__head">
      <div>
        <div class="chart-card__title">BUG 验收</div>
        <div class="chart-card__sub">
          验证通过率与平均验收时长 · 按提交结论时间归属年份（STEADTRACK-20）
        </div>
      </div>
    </div>

    <div class="chart-card__body chart-card__body--pad">
      <el-skeleton v-if="pending" :rows="2" animated />
      <div v-else-if="total === 0" class="chart-empty">所选范围暂无验收记录</div>
      <div v-else class="verify-stats">
        <div class="verify-stats__item">
          <div class="verify-stats__k">验证次数</div>
          <div class="verify-stats__v">{{ total }}</div>
        </div>
        <div class="verify-stats__item">
          <div class="verify-stats__k">通过 / 不通过</div>
          <div class="verify-stats__v">
            {{ props.stats?.passed ?? 0 }} / {{ props.stats?.failed ?? 0 }}
          </div>
        </div>
        <div class="verify-stats__item">
          <div class="verify-stats__k">通过率</div>
          <div class="verify-stats__v">{{ passRate }}</div>
        </div>
        <div class="verify-stats__item">
          <div class="verify-stats__k">平均验收时长</div>
          <div class="verify-stats__v">{{ avgDuration }}</div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.verify-stats {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.verify-stats__item {
  padding: 10px 12px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.verify-stats__k {
  font-size: 11.5px;
  color: var(--n-500);
}

.verify-stats__v {
  margin-top: 4px;
  font-size: 18px;
  font-weight: 600;
  color: var(--n-800);
  font-variant-numeric: tabular-nums;
}

@media (max-width: 720px) {
  .verify-stats {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
