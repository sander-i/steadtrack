<script setup lang="ts">
import type { StageProgressItem } from '@/features/ai/aiFormat'
import { formatAiDateTime } from '@/features/ai/aiFormat'

/**
 * AI 四阶段进度（STEADTRACK-31 §6.2）。
 *
 * 固定顺序：AI 开发 → AI 测试 → AI 验收 → AI 发布。
 * 每个阶段展示：未开始 / 未启用 / 排队中 / 执行中 / 成功 / 失败 / 已取消 / 等待人工，
 * 以及开始结束时间、耗时、执行器与重试次数。
 */
defineProps<{
  items: StageProgressItem[]
}>()
</script>

<template>
  <div class="stage-progress" data-test="ai-stage-progress">
    <div
      v-for="item in items"
      :key="item.stage"
      class="stage-card"
      :class="{
        'stage-card--active': item.status === 'QUEUED' || item.status === 'RUNNING',
        'stage-card--disabled': !item.enabled && !item.job,
        'stage-card--failed': item.status === 'FAILED',
        'stage-card--done': item.status === 'SUCCEEDED',
      }"
      :data-stage="item.stage"
      :data-status="item.status"
      data-test="ai-stage-card"
    >
      <div class="stage-card__head">
        <span class="stage-card__label">{{ item.label }}</span>
        <el-tag
          size="small"
          :type="item.tone"
          :disable-transitions="true"
          data-test="ai-stage-status"
        >
          {{ item.statusLabel }}
        </el-tag>
      </div>

      <div v-if="!item.job" class="stage-card__empty">
        {{ item.enabled ? '尚未开始' : '项目未启用该阶段' }}
      </div>

      <dl v-else class="stage-card__meta">
        <div class="stage-card__row">
          <dt>开始时间</dt>
          <dd data-test="ai-stage-started">{{ formatAiDateTime(item.startedAt) }}</dd>
        </div>
        <div class="stage-card__row">
          <dt>结束时间</dt>
          <dd data-test="ai-stage-finished">{{ formatAiDateTime(item.finishedAt) }}</dd>
        </div>
        <div class="stage-card__row">
          <dt>耗时</dt>
          <dd data-test="ai-stage-elapsed">{{ item.elapsedText }}</dd>
        </div>
        <div class="stage-card__row">
          <dt>执行器</dt>
          <dd data-test="ai-stage-executor">{{ item.executor }}</dd>
        </div>
        <div class="stage-card__row">
          <dt>重试次数</dt>
          <dd data-test="ai-stage-retry">{{ item.retryCount }}</dd>
        </div>
      </dl>
    </div>
  </div>
</template>

<style scoped>
.stage-progress {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
}

.stage-card {
  min-width: 0;
  padding: 11px 12px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.stage-card--active {
  border-color: var(--brand-300);
  background: var(--brand-50);
}

.stage-card--done {
  border-color: var(--success-bd);
}

.stage-card--failed {
  border-color: var(--danger-bd);
  background: var(--danger-bg);
}

.stage-card--disabled {
  background: var(--n-50);
}

.stage-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.stage-card__label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.stage-card__empty {
  margin-top: 8px;
  font-size: 11.5px;
  color: var(--n-500);
}

.stage-card__meta {
  display: flex;
  flex-direction: column;
  gap: 3px;
  margin: 8px 0 0;
}

.stage-card__row {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 11px;
  line-height: 16px;
}

.stage-card__row dt {
  flex: none;
  color: var(--n-500);
}

.stage-card__row dd {
  min-width: 0;
  margin: 0;
  text-align: right;
  color: var(--n-700);
  word-break: break-all;
}

@media (max-width: 1100px) {
  .stage-progress {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 680px) {
  .stage-progress {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
