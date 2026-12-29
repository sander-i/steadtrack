<script setup lang="ts">
import type { KpiCardItem } from './statsTypes'

/** 5 个 KPI 卡（UI 说明 §4.4 / §5.8）：标签 + 数值 + 口径提示 + 迷你折线。 */
defineProps<{
  items: KpiCardItem[]
}>()
</script>

<template>
  <div class="stats-kpis">
    <div
      v-for="item in items"
      :key="item.key"
      class="kpi"
      :class="item.tone === 'danger' ? 'kpi--danger' : undefined"
    >
      <div class="kpi__label">
        <span>{{ item.label }}</span>
        <el-tooltip
          v-if="item.tooltip"
          :content="item.tooltip"
          placement="top"
          :show-after="200"
        >
          <span
            class="kpi__help i-carbon-help-filled text-[12px]"
            tabindex="0"
            :aria-label="`${item.label}口径说明`"
          />
        </el-tooltip>
      </div>
      <div class="kpi__value">
        {{ item.value }}<small v-if="item.unit">{{ item.unit }}</small>
      </div>
      <div v-if="item.sub" class="kpi__sub">{{ item.sub }}</div>
      <svg
        v-if="item.spark"
        class="kpi__spark"
        width="64"
        height="22"
        viewBox="0 0 64 22"
        aria-hidden="true"
      >
        <polyline
          :points="item.spark"
          fill="none"
          :style="{ stroke: item.sparkColor ?? 'var(--chart-1)' }"
          stroke-width="1.6"
          stroke-linecap="round"
          stroke-linejoin="round"
        />
      </svg>
    </div>
  </div>
</template>